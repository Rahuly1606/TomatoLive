package live.tomato.dispatch;

import java.util.concurrent.atomic.AtomicReference;
import live.tomato.common.Committed;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Single-instance optimization. PostgreSQL remains authoritative for unfinished work. */
@Component
public final class DispatchActivity {
    private final JdbcClient db;
    private final boolean enabled;
    private final AtomicReference<Object> generation=new AtomicReference<>(new Object());

    DispatchActivity(JdbcClient db,@Value("${tomato.idle.enabled:false}") boolean enabled) {
        this.db=db;
        this.enabled=enabled;
    }

    public void wakeAfterCommit() {
        if(enabled) Committed.run(()->generation.set(new Object()));
    }

    boolean active() {
        return generation.get()!=null;
    }

    @Scheduled(fixedDelayString="${tomato.idle.check-ms:30000}",initialDelayString="${tomato.idle.check-ms:30000}")
    void check() {
        Object before=generation.get();
        if(!enabled || before==null) return;
        boolean pending=db.sql("""
            select exists(select 1 from outbox)
                or exists(select 1 from offers where status='PENDING')
                or exists(select 1 from orders o where o.status='READY'
                    and not exists(select 1 from assignments a where a.order_id=o.id)
                    and not exists(select 1 from failed_dispatch_jobs j where j.order_id=o.id))
            """).query(Boolean.class).single();
        // A commit during the query invalidates the idle snapshot.
        if(!pending) generation.compareAndSet(before,null);
    }

    // Reconcile out-of-band writes alongside hourly session maintenance.
    @Scheduled(fixedDelay=3600000,initialDelay=3600000)
    void reconcile() {
        if(enabled) generation.compareAndSet(null,new Object());
    }
}
