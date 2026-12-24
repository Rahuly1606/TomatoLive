package live.tomato.dispatch;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
    @Bean Queue parking() { return QueueBuilder.durable("dispatch.parked").build(); }

    // Keep the existing dead-letter topology. Only acknowledge exhausted archive
    // deliveries once the persistent parking copy has been confirmed and routed.
    @Bean org.springframework.amqp.rabbit.retry.MessageRecoverer dispatchRecoverer(
            io.micrometer.core.instrument.MeterRegistry meters) {
        return (message,cause)->{
            if(!"dispatch.failed".equals(message.getMessageProperties().getConsumerQueue())) {
                meters.counter("tomato.dispatch.rejections").increment();
                throw new org.springframework.amqp.AmqpRejectAndDontRequeueException("Dispatch retries exhausted");
            }
            meters.counter("tomato.dispatch.archive.errors").increment();
            var receipt=new CorrelationData(UUID.randomUUID().toString());
            var copy=MessageBuilder.withBody(message.getBody())
                .setContentType(message.getMessageProperties().getContentType())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(receipt.getId());
            Object generation=message.getMessageProperties().getHeader("dispatch-generation");
            if(generation!=null) copy.setHeader("dispatch-generation",generation);
            try {
                rabbit.send("","dispatch.parked",copy.build(),receipt);
                if(!receipt.getFuture().get(3,TimeUnit.SECONDS).isAck() || receipt.getReturned()!=null)
                    throw new IllegalStateException("Parking unconfirmed");
            } catch(Exception failure) {
                if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new org.springframework.amqp.ImmediateRequeueAmqpException("Parking unavailable",failure);
            }
        };
    }

    @Scheduled(scheduler="relayScheduler",fixedDelayString="${OUTBOX_INTERVAL_MS:250}")
    public void relay() throws Exception {
        // One atomic statement commits the claim before broker I/O. A crash leaves
        // a recoverable deadline, and a fast consumer can supersede the claim.
        UUID claim=UUID.randomUUID();
        var batch=db.sql("""
            with due_jobs as (
                select id from outbox where due<=now() order by due,id limit 32 for update skip locked
            )
            update outbox b set claim_id=?,due=now()+interval '30 seconds'
            from due_jobs d where b.id=d.id
            returning b.order_id,coalesce((select max(failure_id) from dispatch_recoveries
                where order_id=b.order_id),0) generation
            """).param(claim).query().listOfRows();
        if(batch.isEmpty()) return;
        try {
            var receipts=new ArrayList<CorrelationData>(batch.size());
            for(var row:batch) {
                CorrelationData receipt=new CorrelationData(UUID.randomUUID().toString());
                rabbit.convertAndSend("","dispatch",row.get("order_id").toString(),message->{
                    message.getMessageProperties().setMessageId(receipt.getId());
                    message.getMessageProperties().setHeader("dispatch-generation",row.get("generation"));
                    return message;
                },receipt);
                receipts.add(receipt);
                org.slf4j.LoggerFactory.getLogger(getClass()).atInfo().addKeyValue("order_id",row.get("order_id"))
                    .addKeyValue("publish_id",receipt.getId()).log("Dispatch publish attempted");
            }
            CompletableFuture.allOf(receipts.stream().map(CorrelationData::getFuture)
                .toArray(CompletableFuture<?>[]::new)).get(3,TimeUnit.SECONDS);
            for(int i=0;i<receipts.size();i++) {
                var receipt=receipts.get(i);
                org.slf4j.LoggerFactory.getLogger(getClass()).atInfo()
                    .addKeyValue("order_id",batch.get(i).get("order_id")).addKeyValue("publish_id",receipt.getId())
                    .addKeyValue("ack",receipt.getFuture().join().isAck()).addKeyValue("returned",receipt.getReturned()!=null)
                    .log("Dispatch publish result");
                if(!receipt.getFuture().join().isAck() || receipt.getReturned()!=null)
                    throw new IllegalStateException("Dispatch broker did not accept message");
            }
        } catch(Exception failure) {
            if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
            db.sql("update outbox set claim_id=null,due=now()+interval '2 seconds' where claim_id=?").param(claim).update();
            throw failure;
        }
        db.sql("delete from outbox where claim_id=?").param(claim).update();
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
