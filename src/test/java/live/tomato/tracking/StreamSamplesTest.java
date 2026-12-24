package live.tomato.tracking;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import live.tomato.common.Actor;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StreamSamplesTest {
    private final TrackingService tracking=mock(TrackingService.class);
    private final AtomicLong nanos=new AtomicLong();
    private final StreamSamples samples=new StreamSamples(tracking,nanos::get);
    private final Actor owner=new Actor(UUID.randomUUID(),"CUSTOMER");
    private final UUID order=UUID.randomUUID();
    private final TrackingService.Snapshot snapshot=new TrackingService.Snapshot(order,"READY",null,null,null,null,null,null);

    @Test void overlappingReadersShareUntilExpiryOrLastDisconnect() throws Exception {
        when(tracking.periodicSnapshot(owner,order)).thenReturn(snapshot);
        try(var first=samples.subscribe(owner,order)) {
            try(var second=samples.subscribe(owner,order); var workers=Executors.newVirtualThreadPerTaskExecutor()) {
                var one=workers.submit(first::read);
                var two=workers.submit(second::read);
                assertThat(one.get()).isSameAs(snapshot);
                assertThat(two.get()).isSameAs(snapshot);
            }
            nanos.set(999_999_999L);
            first.read();
            verify(tracking).periodicSnapshot(owner,order);
            nanos.incrementAndGet();
            first.read();
            verify(tracking,times(2)).periodicSnapshot(owner,order);
        }
        try(var reconnect=samples.subscribe(owner,order)) { reconnect.read(); }
        verify(tracking,times(3)).periodicSnapshot(owner,order);
    }

    @Test void neverSharesAcrossAccountsOrOrdersAndRetriesFailedReads() throws Exception {
        var other=new Actor(UUID.randomUUID(),"CUSTOMER");
        var different=UUID.randomUUID();
        when(tracking.periodicSnapshot(owner,order)).thenThrow(new IllegalStateException()).thenReturn(snapshot);
        when(tracking.periodicSnapshot(other,order)).thenThrow(new SecurityException());
        try(var a=samples.subscribe(owner,order); var b=samples.subscribe(other,order);
            var c=samples.subscribe(owner,different)) {
            assertThatThrownBy(a::read).isInstanceOf(IllegalStateException.class);
            assertThat(a.read()).isSameAs(snapshot);
            assertThatThrownBy(b::read).isInstanceOf(SecurityException.class);
            c.read();
            verify(tracking).periodicSnapshot(owner,different);
        }
    }
}
