package com.tomato.dispatch.service;

import com.tomato.shared.api.ApiException;
import com.tomato.shared.api.ErrorCode;
import com.tomato.orders.domain.OrderStatus;
import com.tomato.riders.service.RiderLocationService;
import com.tomato.riders.dto.RiderOfferAcceptedResponse;
import com.tomato.riders.dto.RiderOffersResponse;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.tomato.tracking.service.TrackingService;

@Service
public class DispatchService {
    private static final int MAX_DEADLOCK_ATTEMPTS = 3;
    private static final int MAX_RETRY_DELAY_SECONDS = 60;
    private static final org.slf4j.Logger log =
        org.slf4j.LoggerFactory.getLogger(DispatchService.class);

    private final JdbcTemplate jdbc;
    private final RiderLocationService locations;
    private final TransactionTemplate transactions;
    private final TrackingService tracking;

    public DispatchService(
        JdbcTemplate jdbc,
        RiderLocationService locations,
        PlatformTransactionManager transactionManager,
        TrackingService tracking) {
        this.jdbc = jdbc;
        this.locations = locations;
        this.transactions = new TransactionTemplate(transactionManager);
        this.tracking = tracking;
    }

    public void dispatchReadyOrder(UUID orderId) {
        List<DispatchSnapshot> snapshots = jdbc.query(
            "SELECT o.status, o.rider_id, r.lat, r.lng FROM orders o " +
                "JOIN restaurant r ON r.id = o.restaurant_id WHERE o.id = ?",
            (rs, rowNum) -> new DispatchSnapshot(
                rs.getString("status"),
                nullableUuid(rs.getString("rider_id")),
                rs.getDouble("lat"),
                rs.getDouble("lng")),
            orderId.toString());
        if (snapshots.isEmpty()) {
            return;
        }

        DispatchSnapshot snapshot = snapshots.getFirst();
        if (!OrderStatus.READY.name().equals(snapshot.status()) || snapshot.riderId() != null) {
            return;
        }

        List<UUID> candidates = locations.nearbyOnlineRiders(snapshot.lat(), snapshot.lng());
        executeWithDeadlockRetry(() ->
            transactions.execute(status -> createOfferInTransaction(orderId, candidates)));
    }

    public RiderOffersResponse getOffers(UUID riderId) {
        List<RiderOffersResponse.OfferSummary> offers = jdbc.query(
            "SELECT id, order_id FROM offer " +
                "WHERE rider_id = ? AND status = 'PENDING' AND expires_at > SYSDATE(6) " +
                "ORDER BY created_at, id",
            (rs, rowNum) -> new RiderOffersResponse.OfferSummary(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("order_id"))),
            riderId.toString());
        return new RiderOffersResponse(offers);
    }

    public RiderOfferAcceptedResponse acceptOffer(UUID riderId, UUID offerId) {
        AcceptResult result = executeWithDeadlockRetry(() ->
            transactions.execute(status -> acceptInTransaction(riderId, offerId)));
        if (result.expired()) {
            // The expiry transaction has committed at this point. Dispatch the
            // next candidate immediately; the outbox remains as the durable
            // retry path if this best-effort dispatch cannot complete.
            dispatchNextCandidateBestEffort(result.orderId());
            throw new ApiException(HttpStatus.CONFLICT, ErrorCode.OFFER_EXPIRED,
                "The rider offer has expired");
        }
        tracking.publishOrderUpdate(result.orderId());
        return new RiderOfferAcceptedResponse(result.offerId(), result.orderId(), "ACCEPTED");
    }

    public void expireDueOffers() {
        List<OfferReference> overdue = jdbc.query(
            "SELECT id, order_id FROM offer " +
                "WHERE status = 'PENDING' AND expires_at <= SYSDATE(6) " +
                "ORDER BY expires_at LIMIT 100",
            (rs, rowNum) -> new OfferReference(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("order_id"))));
        for (OfferReference offer : overdue) {
            try {
                Boolean expired = executeWithDeadlockRetry(() ->
                    transactions.execute(status -> expireInTransaction(offer)));
                if (Boolean.TRUE.equals(expired)) {
                    // Do not make reassignment wait for the next stream poll.
                    // The outbox written by expireInTransaction is still the
                    // durable fallback and duplicate dispatch is idempotent.
                    dispatchNextCandidateBestEffort(offer.orderId());
                }
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(DispatchService.class)
                    .error("Could not expire rider offer {}", offer.offerId(), ex);
            }
        }
    }

    public void sweepReadyOrders() {
        Integer requeuedResult = executeWithDeadlockRetry(() -> transactions.execute(status -> {
            List<UUID> dueOrders = jdbc.query(
                "SELECT o.id FROM orders o " +
                    "WHERE o.status = 'READY' AND o.rider_id IS NULL " +
                    "AND (o.dispatch_retry_at IS NULL OR o.dispatch_retry_at <= SYSDATE(6)) " +
                    "AND NOT EXISTS (SELECT 1 FROM offer f WHERE f.order_id = o.id " +
                    "AND f.status IN ('PENDING', 'ACCEPTED')) " +
                "ORDER BY (o.created_at < DATE_SUB(SYSDATE(6), INTERVAL 15 SECOND)), " +
                    "o.dispatch_retry_at, o.created_at, o.id LIMIT 100 FOR UPDATE SKIP LOCKED",
                (rs, rowNum) -> UUID.fromString(rs.getString("id")));
            for (UUID orderId : dueOrders) {
                jdbc.update(
                    "UPDATE orders SET dispatch_retry_at = SYSDATE(6) WHERE id = ?",
                    orderId.toString());
                insertOutbox(orderId);
            }
            return dueOrders.size();
        }));
        int requeued = requeuedResult == null ? 0 : requeuedResult;
        if (requeued > 0) {
            log.info("Requeued {} READY orders for dispatch", requeued);
        }
    }

    public void recordDispatchFailure(UUID orderId) {
        executeWithDeadlockRetry(() -> transactions.execute(status -> {
            List<LockedOrder> orders = jdbc.query(
                "SELECT status, rider_id, dispatch_round, dispatch_failures FROM orders " +
                    "WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new LockedOrder(
                    rs.getString("status"),
                    nullableUuid(rs.getString("rider_id")),
                    rs.getInt("dispatch_round"),
                    rs.getInt("dispatch_failures")),
                orderId.toString());
            if (orders.isEmpty()) {
                return null;
            }
            LockedOrder order = orders.getFirst();
            if (!OrderStatus.READY.name().equals(order.status()) || order.riderId() != null) {
                return null;
            }
            List<String> liveOffers = jdbc.query(
                "SELECT id FROM offer WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED') FOR UPDATE",
                (rs, rowNum) -> rs.getString("id"), orderId.toString());
            if (liveOffers.isEmpty()) {
                scheduleBackoff(orderId, order.dispatchFailures());
            }
            return null;
        }));
    }

    public void releaseForTerminalOrder(UUID orderId, UUID assignedRiderId, OrderStatus target) {
        if (target != OrderStatus.CANCELLED && target != OrderStatus.DELIVERED) {
            return;
        }

        List<OfferRow> activeOffers = jdbc.query(
            "SELECT id, rider_id, status FROM offer " +
                "WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED') FOR UPDATE",
            (rs, rowNum) -> new OfferRow(
                UUID.fromString(rs.getString("id")),
                UUID.fromString(rs.getString("rider_id")),
                rs.getString("status")),
            orderId.toString());
        if (activeOffers.isEmpty()) {
            return;
        }

        OfferRow offer = activeOffers.getFirst();
        if (assignedRiderId != null && !assignedRiderId.equals(offer.riderId())) {
            throw new IllegalStateException("Order rider does not match its active offer");
        }
        lockRider(offer.riderId());
        if (target == OrderStatus.DELIVERED) {
            if (!"ACCEPTED".equals(offer.status())) {
                throw new IllegalStateException("A delivered order must have an accepted rider offer");
            }
            decrementLoad(offer.riderId(), "current_load");
        } else {
            decrementLoad(offer.riderId(),
                "PENDING".equals(offer.status()) ? "reserved_load" : "current_load");
            jdbc.update("UPDATE offer SET status = 'CANCELLED' WHERE id = ?", offer.offerId().toString());
        }

        insertOrderEvent(orderId, "RIDER_LOAD_RELEASED",
            Map.of("rider_id", offer.riderId().toString(),
                "load_type", target == OrderStatus.DELIVERED ? "CURRENT" : "CANCELLED"));
    }

    private Boolean createOfferInTransaction(UUID orderId, List<UUID> candidates) {
        List<LockedOrder> orders = jdbc.query(
            "SELECT status, rider_id, dispatch_round, dispatch_failures FROM orders " +
                "WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> new LockedOrder(
                rs.getString("status"),
                nullableUuid(rs.getString("rider_id")),
                rs.getInt("dispatch_round"),
                rs.getInt("dispatch_failures")),
            orderId.toString());
        if (orders.isEmpty()) {
            return false;
        }
        LockedOrder order = orders.getFirst();
        if (!OrderStatus.READY.name().equals(order.status()) || order.riderId() != null) {
            return false;
        }
        Integer notDue = jdbc.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE id = ? AND dispatch_retry_at > SYSDATE(6)",
            Integer.class, orderId.toString());
        if (notDue != null && notDue > 0) {
            return false;
        }

        List<String> liveOffers = jdbc.query(
            "SELECT id FROM offer WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED') FOR UPDATE",
            (rs, rowNum) -> rs.getString("id"),
            orderId.toString());
        if (!liveOffers.isEmpty()) {
            return false;
        }

        Set<String> triedRiders = new HashSet<>(jdbc.query(
            "SELECT rider_id FROM offer WHERE order_id = ? AND dispatch_round = ? FOR UPDATE",
            (rs, rowNum) -> rs.getString("rider_id"),
            orderId.toString(), order.dispatchRound()));
        if (!candidates.isEmpty() && candidates.stream()
            .allMatch(riderId -> triedRiders.contains(riderId.toString()))) {
            startNextRound(orderId);
            return false;
        }

        boolean capacityBlocked = false;
        for (UUID riderId : candidates) {
            if (triedRiders.contains(riderId.toString())) {
                continue;
            }
            List<RiderCapacity> riders = jdbc.query(
                "SELECT capacity, current_load, reserved_load, online FROM rider WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new RiderCapacity(
                    rs.getInt("capacity"),
                    rs.getInt("current_load"),
                    rs.getInt("reserved_load"),
                    rs.getBoolean("online")),
                riderId.toString());
            if (riders.isEmpty()) {
                continue;
            }
            RiderCapacity rider = riders.getFirst();
            if (!rider.online()) {
                continue;
            }
            if (rider.currentLoad() + rider.reservedLoad() >= rider.capacity()) {
                    capacityBlocked = true;
                    continue;
            }

            int reserved = jdbc.update(
                "UPDATE rider SET reserved_load = reserved_load + 1 " +
                    "WHERE id = ? AND online = TRUE AND current_load + reserved_load < capacity",
                riderId.toString());
            if (reserved != 1) {
                    capacityBlocked = true;
                continue;
            }

            UUID offerId = UUID.randomUUID();
            jdbc.update(
                "INSERT INTO offer(id, order_id, rider_id, status, expires_at, dispatch_round) " +
                    "VALUES (?, ?, ?, 'PENDING', DATE_ADD(SYSDATE(6), INTERVAL 30 SECOND), ?)",
                offerId.toString(), orderId.toString(), riderId.toString(), order.dispatchRound());
            jdbc.update(
                "UPDATE orders SET dispatch_retry_at = NULL, dispatch_failures = 0 WHERE id = ?",
                orderId.toString());
            insertOrderEvent(orderId, "RIDER_OFFERED",
                Map.of("rider_id", riderId.toString(),
                    "offer_id", offerId.toString(),
                    "dispatch_round", order.dispatchRound()));
            return true;
        }

        if (capacityBlocked) {
            insertCapacityWaitEvent(orderId, order.dispatchFailures());
        }
        scheduleBackoff(orderId, order.dispatchFailures());
        return false;
    }

    private AcceptResult acceptInTransaction(UUID riderId, UUID offerId) {
        List<String> orderIds = jdbc.query(
            "SELECT order_id FROM offer WHERE id = ?",
            (rs, rowNum) -> rs.getString("order_id"),
            offerId.toString());
        if (orderIds.isEmpty()) {
            throw notFound("Rider offer not found");
        }
        UUID orderId = UUID.fromString(orderIds.getFirst());
        List<LockedOrder> orders = jdbc.query(
            "SELECT status, rider_id, dispatch_round, dispatch_failures FROM orders " +
                "WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> new LockedOrder(
                rs.getString("status"),
                nullableUuid(rs.getString("rider_id")),
                rs.getInt("dispatch_round"),
                rs.getInt("dispatch_failures")),
            orderId.toString());
        if (orders.isEmpty()) {
            throw notFound("Order not found");
        }

        List<OfferToAccept> offers = jdbc.query(
            "SELECT rider_id, status, expires_at <= SYSDATE(6) AS is_expired " +
                "FROM offer WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> new OfferToAccept(
                UUID.fromString(rs.getString("rider_id")),
                rs.getString("status"),
                rs.getBoolean("is_expired")),
            offerId.toString());
        if (offers.isEmpty()) {
            throw notFound("Rider offer not found");
        }
        OfferToAccept offer = offers.getFirst();
        if (!riderId.equals(offer.riderId())) {
            throw forbidden("This offer belongs to another rider");
        }
        if ("EXPIRED".equals(offer.status())) {
            return new AcceptResult(offerId, orderId, true);
        }
        if (!"PENDING".equals(offer.status())) {
            throw unavailableOffer();
        }

        LockedOrder order = orders.getFirst();
        if (offer.expired()) {
            lockRider(offer.riderId());
            expireAndRequeue(orderId, offerId, offer.riderId(), order);
            return new AcceptResult(offerId, orderId, true);
        }
        if (!OrderStatus.READY.name().equals(order.status()) || order.riderId() != null) {
            throw unavailableOffer();
        }

        lockRider(riderId);
        int moved = jdbc.update(
            "UPDATE rider SET reserved_load = reserved_load - 1, current_load = current_load + 1 " +
                "WHERE id = ? AND reserved_load > 0",
            riderId.toString());
        if (moved != 1) {
            throw new IllegalStateException("Accepted offer has no reserved rider capacity");
        }
        jdbc.update("UPDATE offer SET status = 'ACCEPTED' WHERE id = ?", offerId.toString());
        jdbc.update(
            "UPDATE orders SET rider_id = ?, dispatch_retry_at = NULL WHERE id = ?",
            riderId.toString(), orderId.toString());
        insertOrderEvent(orderId, "RIDER_ASSIGNED",
            Map.of("rider_id", riderId.toString(), "offer_id", offerId.toString()));
        return new AcceptResult(offerId, orderId, false);
    }

    private Boolean expireInTransaction(OfferReference reference) {
        List<String> orderStatuses = jdbc.query(
            "SELECT status FROM orders WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> rs.getString("status"),
            reference.orderId().toString());
        if (orderStatuses.isEmpty()) {
            return false;
        }
        List<OfferToAccept> offers = jdbc.query(
            "SELECT rider_id, status, expires_at <= SYSDATE(6) AS is_expired " +
                "FROM offer WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> new OfferToAccept(
                UUID.fromString(rs.getString("rider_id")),
                rs.getString("status"),
                rs.getBoolean("is_expired")),
            reference.offerId().toString());
        if (offers.isEmpty()) {
            return false;
        }
        OfferToAccept offer = offers.getFirst();
        if (!"PENDING".equals(offer.status()) || !offer.expired()) {
            return false;
        }

        List<LockedOrder> orderRows = jdbc.query(
            "SELECT status, rider_id, dispatch_round, dispatch_failures FROM orders WHERE id = ?",
            (rs, rowNum) -> new LockedOrder(
                rs.getString("status"),
                nullableUuid(rs.getString("rider_id")),
                rs.getInt("dispatch_round"),
                rs.getInt("dispatch_failures")),
            reference.orderId().toString());
        expireAndRequeue(reference.orderId(), reference.offerId(), offer.riderId(), orderRows.getFirst());
        return true;
    }

    private void expireAndRequeue(UUID orderId, UUID offerId, UUID riderId, LockedOrder order) {
        int released = jdbc.update(
            "UPDATE rider SET reserved_load = reserved_load - 1 " +
                "WHERE id = ? AND reserved_load > 0",
            riderId.toString());
        if (released != 1) {
            throw new IllegalStateException("Expired offer has no reserved rider capacity");
        }
        jdbc.update("UPDATE offer SET status = 'EXPIRED' WHERE id = ?", offerId.toString());
        insertOrderEvent(orderId, "RIDER_OFFER_EXPIRED",
            Map.of("rider_id", riderId.toString(), "offer_id", offerId.toString()));
        if (OrderStatus.READY.name().equals(order.status()) && order.riderId() == null) {
            jdbc.update(
                "UPDATE orders SET dispatch_retry_at = SYSDATE(6), dispatch_failures = 0 WHERE id = ?",
                orderId.toString());
            insertOutbox(orderId);
        }
    }

    private void dispatchNextCandidateBestEffort(UUID orderId) {
        try {
            dispatchReadyOrder(orderId);
        } catch (RuntimeException ex) {
            // The committed outbox row is the durable retry path. Expiry and
            // late-accept responses must still return their contract status
            // when an immediate Redis/DB dispatch attempt is unavailable.
            log.warn("Immediate rider reassignment failed for order {}", orderId, ex);
        }
    }

    private void startNextRound(UUID orderId) {
        jdbc.update(
            "UPDATE orders SET dispatch_round = dispatch_round + 1, dispatch_failures = 0, " +
                "dispatch_retry_at = DATE_ADD(SYSDATE(6), INTERVAL 60 SECOND) WHERE id = ?",
            orderId.toString());
        insertOrderEvent(orderId, "DISPATCH_ROUND_DELAYED",
            Map.of("delay_seconds", 60));
    }

    private void scheduleBackoff(UUID orderId, int failures) {
        int delaySeconds = Math.min(MAX_RETRY_DELAY_SECONDS, 1 << Math.min(failures, 6));
        jdbc.update(
            "UPDATE orders SET dispatch_retry_at = DATE_ADD(SYSDATE(6), INTERVAL " +
                delaySeconds + " SECOND), dispatch_failures = dispatch_failures + 1 WHERE id = ?",
            orderId.toString());
    }

    private void lockRider(UUID riderId) {
        List<String> riders = jdbc.query(
            "SELECT id FROM rider WHERE id = ? FOR UPDATE",
            (rs, rowNum) -> rs.getString("id"),
            riderId.toString());
        if (riders.isEmpty()) {
            throw new IllegalStateException("Offer references a missing rider");
        }
    }

    private void decrementLoad(UUID riderId, String column) {
        if (!"reserved_load".equals(column) && !"current_load".equals(column)) {
            throw new IllegalArgumentException("Unsupported rider load column");
        }
        int updated = jdbc.update(
            "UPDATE rider SET " + column + " = " + column + " - 1 WHERE id = ? AND " + column + " > 0",
            riderId.toString());
        if (updated != 1) {
            throw new IllegalStateException("Rider load could not be released exactly once");
        }
    }

    private void insertOutbox(UUID orderId) {
        jdbc.update(
            "INSERT INTO dispatch_outbox(id, order_id, payload) VALUES (?, ?, JSON_OBJECT('order_id', ?))",
            UUID.randomUUID().toString(), orderId.toString(), orderId.toString());
    }

    private void insertCapacityWaitEvent(UUID orderId, int dispatchFailures) {
        jdbc.update(
            "INSERT INTO order_events(id, order_id, type, data) " +
                "VALUES (?, ?, 'DISPATCH_CAPACITY_BLOCKED', JSON_OBJECT('dispatch_failures', ?))",
            UUID.randomUUID().toString(), orderId.toString(), dispatchFailures);
    }

    private void insertOrderEvent(UUID orderId, String type, Map<String, Object> values) {
        String riderId = (String) values.get("rider_id");
        String offerId = (String) values.get("offer_id");
        Integer round = (Integer) values.get("dispatch_round");
        Integer delaySeconds = (Integer) values.get("delay_seconds");
        String loadType = (String) values.get("load_type");
        jdbc.update(
            "INSERT INTO order_events(id, order_id, type, data) " +
                "VALUES (?, ?, ?, JSON_OBJECT('rider_id', ?, 'offer_id', ?, 'dispatch_round', ?, " +
                "'delay_seconds', ?, 'load_type', ?))",
            UUID.randomUUID().toString(), orderId.toString(), type,
            riderId, offerId, round, delaySeconds, loadType);
    }

    private UUID nullableUuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }

    private <T> T executeWithDeadlockRetry(Supplier<T> operation) {
        for (int attempt = 1; attempt <= MAX_DEADLOCK_ATTEMPTS; attempt++) {
            try {
                return operation.get();
            } catch (DataAccessException ex) {
                if (!isDeadlock(ex)) {
                    throw ex;
                }
                if (attempt == MAX_DEADLOCK_ATTEMPTS) {
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.DATABASE_BUSY,
                        "Dispatch transaction could not complete after limited deadlock retries",
                        Map.of("attempts", MAX_DEADLOCK_ATTEMPTS));
                }
                try {
                    Thread.sleep(attempt * 25L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, ErrorCode.DATABASE_BUSY,
                        "Dispatch transaction retry was interrupted");
                }
            }
        }
        throw new IllegalStateException("Deadlock retry loop ended unexpectedly");
    }

    private boolean isDeadlock(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof DeadlockLoserDataAccessException) {
                return true;
            }
            if (cause instanceof SQLException sql
                && (sql.getErrorCode() == 1213 || "40001".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, message);
    }

    private ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, message);
    }

    private ApiException unavailableOffer() {
        return new ApiException(HttpStatus.CONFLICT, ErrorCode.OFFER_UNAVAILABLE,
            "The rider offer is no longer available");
    }

    private record DispatchSnapshot(String status, UUID riderId, double lat, double lng) {}
    private record LockedOrder(String status, UUID riderId, int dispatchRound, int dispatchFailures) {}
    private record RiderCapacity(int capacity, int currentLoad, int reservedLoad, boolean online) {}
    private record OfferRow(UUID offerId, UUID riderId, String status) {}
    private record OfferToAccept(UUID riderId, String status, boolean expired) {}
    private record OfferReference(UUID offerId, UUID orderId) {}
    private record AcceptResult(UUID offerId, UUID orderId, boolean expired) {}
}
