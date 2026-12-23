package live.tomato.dispatch;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;

@Configuration
public class DispatchQueue {
    private final JdbcClient db;
    private final RabbitTemplate rabbit;
    private final DispatchService dispatch;
    DispatchQueue(JdbcClient db,RabbitTemplate rabbit,DispatchService dispatch) {
        this.db=db; this.rabbit=rabbit; this.dispatch=dispatch;
    }
    @Bean Queue jobs() { return QueueBuilder.durable("dispatch").deadLetterExchange("").deadLetterRoutingKey("dispatch.failed").build(); }
    @Bean Queue failures() { return QueueBuilder.durable("dispatch.failed").build(); }
    @Scheduled(initialDelay=30000,fixedDelay=30000)
    public void logQueueHealth() {
        rabbit.execute(channel -> {
            var jobs=channel.queueDeclarePassive("dispatch");
            var failures=channel.queueDeclarePassive("dispatch.failed");
            org.slf4j.LoggerFactory.getLogger(getClass()).atInfo()
                .addKeyValue("ready",jobs.getMessageCount()).addKeyValue("consumers",jobs.getConsumerCount())
                .addKeyValue("failed_ready",failures.getMessageCount()).addKeyValue("failure_consumers",failures.getConsumerCount())
                .log("Dispatch queue health");
            return null;
        });
    }
    @Scheduled(fixedDelayString="${OUTBOX_INTERVAL_MS:250}") @Transactional(rollbackFor=Exception.class)
    public void relay() throws Exception {
        var batch=db.sql("""
            select b.id,b.order_id,coalesce((select max(failure_id) from dispatch_recoveries
                where order_id=b.order_id),0) generation
            from outbox b where due<=now() order by due,id limit 32 for update of b skip locked
            """).query().listOfRows();
        if(batch.isEmpty()) return;
        // Pipeline publishes, but keep every row locked until the entire batch is confirmed.
        var receipts=new ArrayList<CorrelationData>(batch.size());
        for(var row:batch) {
            CorrelationData receipt=new CorrelationData(UUID.randomUUID().toString());
            rabbit.convertAndSend("","dispatch",row.get("order_id").toString(),message->{
                message.getMessageProperties().setHeader("dispatch-generation",row.get("generation"));
                return message;
            },receipt);
            receipts.add(receipt);
        }
        for(var receipt:receipts) {
            if(!receipt.getFuture().get(3,TimeUnit.SECONDS).isAck() || receipt.getReturned()!=null)
                throw new IllegalStateException("Dispatch broker did not accept message");
        }
        db.sql("delete from outbox where id in (:ids)")
            .param("ids",batch.stream().map(row->row.get("id")).toList()).update();
    }
    @RabbitListener(queues="dispatch") public void receive(String order) { dispatch.search(UUID.fromString(order)); }
    @Transactional
    public void archiveFailure(String message) {
        archiveFailure(message,0L);
    }
    @RabbitListener(queues="dispatch.failed",concurrency="1") @Transactional
    public void archiveFailure(String message,
            @org.springframework.messaging.handler.annotation.Header(name="dispatch-generation",defaultValue="0") long generation) {
        UUID order=UUID.fromString(message);
        // A previously published copy may already have succeeded or scheduled a retry.
        if(!"READY".equals(db.sql("select status from orders where id=? for update")
            .param(order).query(String.class).optional().orElse(null))) return;
        // A delayed dead letter from a previous recovery window cannot close the new one.
        boolean unresolved=db.sql("""
            select exists(select 1 from orders o where id=?
                  and coalesce((select max(failure_id) from dispatch_recoveries where order_id=o.id),0)=?
                  and not exists(select 1 from assignments where order_id=o.id)
                  and not exists(select 1 from offers where order_id=o.id and status='PENDING')
                  and not exists(select 1 from failed_dispatch_jobs where order_id=o.id)
                  and not exists(select 1 from outbox where order_id=o.id)
            )
            """).params(order,generation).query(Boolean.class).single();
        if(unresolved) dispatch.archive(order,"QUEUE_FAILURE");
    }
}
