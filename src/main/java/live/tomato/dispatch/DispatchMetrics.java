package live.tomato.dispatch;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.atomic.AtomicLong;

@Component
class DispatchMetrics {
    private final RabbitAdmin rabbit;
    private final JdbcClient db;
    private final AtomicLong depth,expired,assigned,failed;
    DispatchMetrics(ConnectionFactory factory,JdbcClient db,MeterRegistry metrics) {
        this.db=db;
        rabbit=new RabbitAdmin(factory);
        depth=metrics.gauge("tomato.dispatch.queue.depth",new AtomicLong());
        expired=metrics.gauge("tomato.offers.expired",new AtomicLong());
        assigned=metrics.gauge("tomato.assignments",new AtomicLong());
        failed=metrics.gauge("tomato.dispatch.failures",new AtomicLong());
    }
    @Scheduled(fixedDelay=30000,initialDelay=20000) public void sample() {
        var info=rabbit.getQueueInfo("dispatch");
        if(info!=null) depth.set(info.getMessageCount());
        expired.set(db.sql("select count(*) from offers where status='EXPIRED'").query(Long.class).single());
        assigned.set(db.sql("select count(*) from assignments").query(Long.class).single());
        failed.set(db.sql("select count(*) from failed_dispatch_jobs").query(Long.class).single());
    }
}
