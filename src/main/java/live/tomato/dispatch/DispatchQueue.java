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
    @Scheduled(fixedDelayString="${OUTBOX_INTERVAL_MS:250}") @Transactional(rollbackFor=Exception.class)
    public void relay() throws Exception {
        var batch=db.sql("select id,order_id from outbox where due<=now() order by due,id limit 32 for update skip locked").query().listOfRows();
        if(batch.isEmpty()) return;
        // Pipeline publishes, but keep every row locked until the entire batch is confirmed.
        var receipts=new ArrayList<CorrelationData>(batch.size());
        for(var row:batch) {
            CorrelationData receipt=new CorrelationData(UUID.randomUUID().toString());
            rabbit.convertAndSend("","dispatch",row.get("order_id").toString(),receipt);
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
    @RabbitListener(queues="dispatch.failed",concurrency="1") @Transactional
    public void archiveFailure(String message) {
        UUID order=UUID.fromString(message);
        db.sql("insert into failed_dispatch_jobs(order_id) values(?)").param(order).update();
        db.sql("insert into dispatch_attempts(order_id,reason) values(?,'QUEUE_FAILURE')").param(order).update();
        db.sql("insert into notifications(user_id,order_id,kind) select customer_id,id,'DISPATCH_FAILURE' from orders where id=?").param(order).update();
    }
}
