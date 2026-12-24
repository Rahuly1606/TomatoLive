package live.tomato.dispatch;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DispatchActivityTest {
    private final JdbcClient db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    private final DispatchActivity activity=new DispatchActivity(db,true);

    @Test void failedSnapshotKeepsWorkersRunning() {
        when(db.sql(anyString()).query(Boolean.class).single()).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(activity::check).isInstanceOf(IllegalStateException.class);
        assertThat(activity.active()).isTrue();
    }

    @Test void concurrentWakeInvalidatesAnEmptySnapshot() {
        when(db.sql(anyString()).query(Boolean.class).single()).thenAnswer(call->{
            activity.wakeAfterCommit();
            return false;
        }).thenReturn(false);
        activity.check();
        assertThat(activity.active()).isTrue();
        activity.check();
        assertThat(activity.active()).isFalse();
        activity.reconcile();
        assertThat(activity.active()).isTrue();
    }

    @Test void disabledModeDoesNotPollForIdleState() {
        var alwaysOn=new DispatchActivity(db,false);
        alwaysOn.check();
        assertThat(alwaysOn.active()).isTrue();
        verifyNoInteractions(db);
    }

    @Test void allIdleSchedulesSkipTheirDelegates() throws Exception {
        when(db.sql(anyString()).query(Boolean.class).single()).thenReturn(false);
        activity.check();
        var schedules=new DispatchSchedules(activity,mock(DispatchQueue.class),mock(DispatchService.class),mock(DispatchMetrics.class));
        schedules.relay();
        schedules.expire();
        schedules.expireDispatchWindows();
        schedules.recoverStrandedOrders();
        schedules.sampleDatabase();
        verifyNoInteractions(schedules.queue(),schedules.service(),schedules.metrics());
    }
}
