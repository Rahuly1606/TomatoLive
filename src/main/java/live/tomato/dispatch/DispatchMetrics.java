package live.tomato.dispatch;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DispatchMetrics {
    private final RabbitAdmin rabbit;
    private final JdbcClient db;
    private final AtomicLong depth,dead,parked,expired,assigned,failed,backlog,readyAge,incidentAge;
    private final AtomicLong brokerUp,dbUp,brokerTime,dbTime;

    DispatchMetrics(ConnectionFactory factory,JdbcClient db,MeterRegistry metrics) {
        this.db=db;
        rabbit=new RabbitAdmin(factory);
        depth=metrics.gauge("tomato.dispatch.queue.depth",new AtomicLong(-1));
        dead=metrics.gauge("tomato.dispatch.failed.depth",new AtomicLong(-1));
        parked=metrics.gauge("tomato.dispatch.parked.depth",new AtomicLong(-1));
        expired=metrics.gauge("tomato.offers.expired",new AtomicLong(-1));
        assigned=metrics.gauge("tomato.assignments",new AtomicLong(-1));
        failed=metrics.gauge("tomato.dispatch.failures",new AtomicLong(-1));
        backlog=metrics.gauge("tomato.outbox.depth",new AtomicLong(-1));
        readyAge=metrics.gauge("tomato.dispatch.oldest.ready.seconds",new AtomicLong(-1));
        incidentAge=metrics.gauge("tomato.dispatch.oldest.incident.seconds",new AtomicLong(-1));
        brokerUp=metrics.gauge("tomato.dispatch.broker.sample.up",new AtomicLong());
        dbUp=metrics.gauge("tomato.dispatch.database.sample.up",new AtomicLong());
        brokerTime=metrics.gauge("tomato.dispatch.broker.sample.timestamp",new AtomicLong());
        dbTime=metrics.gauge("tomato.dispatch.database.sample.timestamp",new AtomicLong());
    }

    @Scheduled(fixedDelay=30000,initialDelay=20000)
    public void sampleBroker() {
        try {
            var jobs=rabbit.getQueueInfo("dispatch");
            var failures=rabbit.getQueueInfo("dispatch.failed");
            var parking=rabbit.getQueueInfo("dispatch.parked");
            if(jobs==null || failures==null || parking==null) throw new IllegalStateException("Missing dispatch queue");
            depth.set(jobs.getMessageCount());
            dead.set(failures.getMessageCount());
            parked.set(parking.getMessageCount());
            brokerTime.set(java.time.Instant.now().getEpochSecond());
            brokerUp.set(1);
            org.slf4j.LoggerFactory.getLogger(getClass()).atInfo()
                .addKeyValue("ready",depth.get()).addKeyValue("consumers",jobs.getConsumerCount())
                .addKeyValue("failed_ready",dead.get()).addKeyValue("failure_consumers",failures.getConsumerCount())
                .addKeyValue("parked",parked.get()).log("Dispatch queue health");
        } catch(RuntimeException unavailable) {
            brokerUp.set(0);
            depth.set(-1);
            dead.set(-1);
            parked.set(-1);
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Dispatch broker sample unavailable");
        }
    }

    @Scheduled(fixedDelay=30000,initialDelay=20000)
    public void sampleDatabase() {
        try {
            var row=db.sql("""
                select (select count(*) from offers where status='EXPIRED') expired,
                       (select count(*) from assignments) assigned,
                       (select count(*) from failed_dispatch_jobs) failed,
                       (select coalesce(extract(epoch from now()-min(at))::bigint,0) from failed_dispatch_jobs) incident_age,
                       (select count(*) from outbox) backlog,
                       coalesce((select greatest(0,extract(epoch from now()-min(coalesce(
                           (select retried_at from dispatch_recoveries where order_id=o.id
                            order by failure_id desc limit 1),o.updated_at))))::bigint
                           from orders o where o.status='READY'
                           and not exists(select 1 from failed_dispatch_jobs j where j.order_id=o.id)
                           and not exists(select 1 from assignments a where a.order_id=o.id)),0) age
                """).query().singleRow();
            expired.set((long)row.get("expired"));
            assigned.set((long)row.get("assigned"));
            failed.set((long)row.get("failed"));
            backlog.set((long)row.get("backlog"));
            incidentAge.set((long)row.get("incident_age"));
            readyAge.set((long)row.get("age"));
            dbTime.set(java.time.Instant.now().getEpochSecond());
            dbUp.set(1);
        } catch(RuntimeException unavailable) {
            dbUp.set(0);
            for(var gauge:java.util.List.of(expired,assigned,failed,backlog,readyAge,incidentAge)) gauge.set(-1);
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("Dispatch database sample unavailable");
        }
    }
}
