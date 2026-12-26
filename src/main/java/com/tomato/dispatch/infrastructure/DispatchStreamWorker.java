package com.tomato.dispatch.infrastructure;
import com.tomato.dispatch.service.DispatchService;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Callable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class DispatchStreamWorker {
    public static final String STREAM_KEY = "dispatch:ready";
    public static final String CONSUMER_GROUP = "dispatch-workers";
    private static final Logger log = LoggerFactory.getLogger(DispatchStreamWorker.class);
    private static final int BATCH_SIZE = 100;
    private static final Duration ABANDONED_MESSAGE_AGE = Duration.ofSeconds(30);

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final DispatchService dispatch;
    private final String consumerName = "worker-" + UUID.randomUUID();
    private final ExecutorService dispatchExecutor;

    public DispatchStreamWorker(
        JdbcTemplate jdbc,
        StringRedisTemplate redis,
        DispatchService dispatch,
        @Value("${dispatch.worker-concurrency:8}") int workerConcurrency) {
        if (workerConcurrency < 1) {
            throw new IllegalArgumentException("Dispatch worker concurrency must be positive");
        }
        this.jdbc = jdbc;
        this.redis = redis;
        this.dispatch = dispatch;
        this.dispatchExecutor = Executors.newFixedThreadPool(workerConcurrency, runnable -> {
            Thread thread = new Thread(runnable, "dispatch-worker");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        dispatchExecutor.shutdownNow();
    }

    @PostConstruct
    public void initializeConsumerGroup() {
        StreamOperations<String, String, String> streams = redis.<String, String>opsForStream();
        if (!Boolean.TRUE.equals(redis.hasKey(STREAM_KEY))) {
            streams.add(STREAM_KEY, Map.of("_init", "1"));
        }
        try {
            streams.createGroup(STREAM_KEY, ReadOffset.latest(), CONSUMER_GROUP);
        } catch (RedisSystemException ex) {
            if (!isExistingGroup(ex)) {
                throw ex;
            }
        }
    }

    public int publishOutboxBatch() {
        List<OutboxMessage> messages = jdbc.query(
            "SELECT id, order_id FROM dispatch_outbox WHERE published_at IS NULL " +
            "ORDER BY (created_at < DATE_SUB(SYSDATE(6), INTERVAL 15 SECOND)), " +
                "created_at, id LIMIT ?",
            (rs, rowNum) -> new OutboxMessage(
                rs.getString("id"), rs.getString("order_id")),
            BATCH_SIZE);
        StreamOperations<String, String, String> streams = redis.<String, String>opsForStream();
        int published = 0;
        for (OutboxMessage message : messages) {
            try {
                var streamId = streams.add(STREAM_KEY, Map.of(
                    "outbox_id", message.id(),
                    "order_id", message.orderId()));
                log.info("dispatch_stage=stream_published order_id={} outbox_id={} stream_id={}",
                    message.orderId(), message.id(), streamId);
                jdbc.update(
                    "UPDATE dispatch_outbox SET published_at = SYSDATE(6) " +
                        "WHERE id = ? AND published_at IS NULL",
                    message.id());
                published++;
            } catch (DataAccessException ex) {
                log.error("Could not publish dispatch outbox message {}", message.id(), ex);
                break;
            }
        }
        return published;
    }

    public void consumeStreamBatch() {
        initializeConsumerGroup();
        reclaimPendingMessages(ABANDONED_MESSAGE_AGE);
        StreamOperations<String, String, String> streams = redis.<String, String>opsForStream();
        List<MapRecord<String, String, String>> records = streams.read(
            Consumer.from(CONSUMER_GROUP, consumerName),
            StreamReadOptions.empty().count(BATCH_SIZE),
            StreamOffset.create(STREAM_KEY, ReadOffset.lastConsumed()));
        processRecords(records);
    }

    public int reclaimPendingMessages(Duration minIdleTime) {
        initializeConsumerGroup();
        StreamOperations<String, String, String> streams = redis.<String, String>opsForStream();
        PendingMessages pending = streams.pending(
            STREAM_KEY, CONSUMER_GROUP, Range.unbounded(), BATCH_SIZE);
        int reclaimed = 0;
        for (PendingMessage message : pending) {
            if (message.getElapsedTimeSinceLastDelivery().compareTo(minIdleTime) < 0) {
                continue;
            }
            List<MapRecord<String, String, String>> records = streams.claim(
                STREAM_KEY, CONSUMER_GROUP, consumerName, minIdleTime, message.getId());
            processRecords(records);
            reclaimed += records.size();
        }
        return reclaimed;
    }

    private void processRecords(List<MapRecord<String, String, String>> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        try {
            List<Future<Void>> futures = dispatchExecutor.invokeAll(
                records.stream().map(record -> (Callable<Void>) () -> {
                    processRecord(record);
                    return null;
                }).toList());
            for (Future<?> future : futures) {
                future.get();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Dispatch worker interrupted", interrupted);
        } catch (java.util.concurrent.ExecutionException failed) {
            throw new IllegalStateException("Dispatch worker failed", failed.getCause());
        }
    }

    private void processRecord(MapRecord<String, String, String> record) {
        StreamOperations<String, String, String> streams = redis.<String, String>opsForStream();
        String orderIdText = record.getValue().get("order_id");
        if (orderIdText == null) {
            log.error("Dispatch stream record {} has no order_id", record.getId());
            streams.acknowledge(STREAM_KEY, CONSUMER_GROUP, record.getId());
            return;
        }

        UUID orderId;
        try {
            orderId = UUID.fromString(orderIdText);
        } catch (IllegalArgumentException ex) {
            log.error("Dispatch stream record {} has an invalid order_id", record.getId(), ex);
            streams.acknowledge(STREAM_KEY, CONSUMER_GROUP, record.getId());
            return;
        }

        try {
            log.info(
                "dispatch_stage=worker_picked_up order_id={} outbox_id={} stream_id={} picked_up_at={}",
                orderId, record.getValue().get("outbox_id"), record.getId(), Instant.now());
            dispatch.dispatchReadyOrder(orderId);
            streams.acknowledge(STREAM_KEY, CONSUMER_GROUP, record.getId());
        } catch (RuntimeException ex) {
            log.error("Dispatch stream processing failed for order {}", orderId, ex);
            try {
                dispatch.recordDispatchFailure(orderId);
            } catch (RuntimeException retryFailure) {
                log.error("Could not record dispatch retry state for order {}", orderId,
                    retryFailure);
            }
        }
    }

    private boolean isExistingGroup(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && message.contains("BUSYGROUP")) {
                return true;
            }
        }
        return false;
    }

    private record OutboxMessage(String id, String orderId) {}
}
