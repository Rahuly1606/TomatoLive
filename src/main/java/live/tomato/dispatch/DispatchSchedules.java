package live.tomato.dispatch;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// Check before entering a transactional service so idle ticks never borrow a connection.
@Component
record DispatchSchedules(DispatchActivity activity,DispatchQueue queue,DispatchService service,DispatchMetrics metrics) {
    @Scheduled(scheduler="relayScheduler",fixedDelayString="${OUTBOX_INTERVAL_MS:250}")
    void relay() throws Exception {
        if(activity.active()) queue.relay();
    }

    @Scheduled(scheduler="sweepScheduler",fixedDelay=5000)
    void expireDispatchWindows() {
        if(activity.active()) service.expireDispatchWindows();
    }

    @Scheduled(scheduler="sweepScheduler",fixedDelay=30000)
    void recoverStrandedOrders() {
        if(activity.active()) service.recoverStrandedOrders();
    }

    @Scheduled(scheduler="sweepScheduler",fixedDelay=750)
    void expire() {
        if(activity.active()) service.expire();
    }

    @Scheduled(fixedDelay=30000,initialDelay=20000)
    void sampleDatabase() {
        if(activity.active()) metrics.sampleDatabase();
    }
}
