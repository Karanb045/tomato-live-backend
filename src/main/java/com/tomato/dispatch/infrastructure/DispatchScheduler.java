package com.tomato.dispatch.infrastructure;
import com.tomato.dispatch.service.DispatchService;

import com.tomato.riders.service.RiderLocationService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "dispatch.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class DispatchScheduler {
    private final DispatchStreamWorker streamWorker;
    private final DispatchService dispatch;
    private final RiderLocationService locations;

    public DispatchScheduler(
        DispatchStreamWorker streamWorker,
        DispatchService dispatch,
        RiderLocationService locations) {
        this.streamWorker = streamWorker;
        this.dispatch = dispatch;
        this.locations = locations;
    }

    @Scheduled(fixedDelay = 100)
    public void publishReadyOrders() {
        streamWorker.publishOutboxBatch();
    }

    @Scheduled(fixedDelay = 100)
    public void consumeReadyOrders() {
        streamWorker.consumeStreamBatch();
    }

    @Scheduled(fixedDelay = 1_000)
    public void expireOffers() {
        dispatch.expireDueOffers();
    }

    @Scheduled(fixedDelay = 5_000)
    public void retryReadyOrders() {
        dispatch.sweepReadyOrders();
    }

    @Scheduled(fixedDelay = 5_000)
    public void removeStaleRiders() {
        locations.removeStaleLocations();
    }
}
