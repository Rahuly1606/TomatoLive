package live.tomato.tracking;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import live.tomato.common.Actor;

/** Share only periodic reads for already authorized streams on this instance. */
final class StreamSamples {
    private record Key(Actor owner,UUID order) {}
    private final ConcurrentHashMap<Key,Sample> active=new ConcurrentHashMap<>();
    private final TrackingService tracking;
    private final LongSupplier clock;

    StreamSamples(TrackingService tracking,LongSupplier clock) {
        this.tracking=tracking;
        this.clock=clock;
    }

    Sample subscribe(Actor owner,UUID order) {
        return active.compute(new Key(owner,order),(key,current)->{
            var sample=current==null?new Sample(key):current;
            sample.readers++;
            return sample;
        });
    }

    final class Sample implements AutoCloseable {
        private final Key key;
        private final ReentrantLock lock=new ReentrantLock();
        private int readers; // changed only inside active.compute
        private TrackingService.Snapshot value;
        private long sampledAt;

        private Sample(Key key) { this.key=key; }

        TrackingService.Snapshot read() throws InterruptedException {
            lock.lockInterruptibly();
            try {
                long now=clock.getAsLong();
                if(value==null || now-sampledAt>=TimeUnit.SECONDS.toNanos(1)) {
                    value=tracking.periodicSnapshot(key.owner(),key.order());
                    sampledAt=now;
                }
                return value;
            } finally { lock.unlock(); }
        }

        @Override public void close() {
            active.compute(key,(k,current)->--readers==0?null:this);
        }
    }
}
