package live.tomato.dispatch;
import java.util.*;
import live.tomato.rider.Locations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class DispatchService {
    final JdbcClient db;
    final Locations locations;
    DispatchService(JdbcClient db,Locations locations) { this.db=db; this.locations=locations; }
    private void retry(UUID order,int seconds) {
        // A fast consumer can finish before the relay removes the original outbox row.
        db.sql("""
            insert into outbox(order_id,due) values(?,now()+make_interval(secs=>?))
            on conflict(order_id) do update set due=excluded.due
            """)
            .params(order,seconds).update();
    }
    private void attempt(UUID order,String reason) {
        db.sql("insert into dispatch_attempts(order_id,reason) values(?,?)").params(order,reason).update();
        org.slf4j.LoggerFactory.getLogger(getClass()).atInfo().addKeyValue("order_id",order).addKeyValue("result",reason).log("Dispatch attempt");
    }
    @Transactional
    public void search(UUID order) {
        var o=db.sql("select status,pickup_lat,pickup_lng from orders where id=? for update").param(order).query().singleRow();
        if(!"READY".equals(o.get("status")) || db.sql("""
            select exists(select 1 from assignments where order_id=? union all select 1 from offers where order_id=? and status='PENDING')
            """).params(order,order).query(Boolean.class).single()) return;
        var ranked=locations.nearby((double)o.get("pickup_lat"),(double)o.get("pickup_lng"));
        var selected=db.sql("""
                select r.id from unnest(string_to_array(?,',')::uuid[]) with ordinality as candidate(id,rank)
                join riders r on r.id=candidate.id join accounts a on a.id=r.id where r.available and a.enabled and r.active<r.capacity
                and not exists(select 1 from offers where order_id=? and rider_id=r.id)
                and (select count(*) from offers pending where pending.rider_id=r.id and pending.status='PENDING'
                    and pending.expires_at>clock_timestamp())<r.capacity-r.active
                order by candidate.rank limit 1 for update of r skip locked
                """).params(String.join(",",ranked),order).query(UUID.class).optional();
        if(selected.isPresent() && locations.latest(selected.get()).isPresent()) {
            UUID rider=selected.get();
            db.sql("insert into offers(id,order_id,rider_id,status) values(?,?,?,'PENDING')").params(UUID.randomUUID(),order,rider).update();
            db.sql("insert into notifications(user_id,order_id,kind) values(?,?,'NEW_OFFER')").params(rider,order).update();
            attempt(order,"OFFERED");
            return;
        }
        attempt(order,"NO_ELIGIBLE_RIDER");
        retry(order,15);
    }
    @Transactional
    public void decide(UUID rider,UUID offer,boolean accept) {
        UUID order=db.sql("select order_id from offers where id=? and rider_id=?").params(offer,rider).query(UUID.class).optional()
            .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown offer"));
        db.sql("select id from orders where id=? for update").param(order).query(UUID.class).single();
        if(accept) {
            int reserved=db.sql("""
                update riders set active=active+1 where id=? and available and active<capacity and exists(select 1 from accounts where id=? and enabled)
                """).params(rider,rider).update();
            if(reserved==0 || locations.latest(rider).isEmpty()) throw new ResponseStatusException(CONFLICT,"Rider offline or capacity exhausted");
        }
        if(db.sql("update offers set status=? where id=? and status='PENDING' and expires_at>clock_timestamp()")
            .params(accept?"ACCEPTED":"REJECTED",offer).update()!=1) throw new ResponseStatusException(CONFLICT,"Offer expired or already resolved");
        if(accept) {
            db.sql("insert into assignments(order_id,rider_id) values(?,?)").params(order,rider).update();
            db.sql("insert into notifications(user_id,order_id,kind) select customer_id,id,'RIDER_ASSIGNED' from orders where id=?").param(order).update();
        } else retry(order,0);
        attempt(order,accept?"ASSIGNED":"REJECTED");
    }
    // Recover stranded orders after a restart or a lost broker delivery. Leave terminal
    // failures for operator review and allow recently published messages time to arrive.
    @Scheduled(fixedDelay=30000) @Transactional
    public void recoverStrandedOrders() {
        db.sql("""
            insert into outbox(order_id)
            select o.id from orders o
            where o.status='READY' and o.updated_at<now()-interval '60 seconds'
              and not exists(select 1 from assignments a where a.order_id=o.id)
              and not exists(select 1 from offers f where f.order_id=o.id and f.status='PENDING')
              and not exists(select 1 from outbox b where b.order_id=o.id)
              and not exists(select 1 from failed_dispatch_jobs j where j.order_id=o.id)
              and not exists(select 1 from dispatch_attempts d where d.order_id=o.id and d.at>now()-interval '60 seconds')
            order by o.updated_at limit 100 for update of o skip locked
            on conflict(order_id) do nothing
            """).update();
    }
    @Scheduled(fixedDelay=750) @Transactional
    public void expire() {
        var expired=db.sql("""
            select o.id from orders o join offers f on f.order_id=o.id where f.status='PENDING' and f.expires_at<=clock_timestamp()
            order by f.expires_at limit 100 for update of o skip locked
            """).query(UUID.class).list();
        for(UUID order:expired) {
            if(db.sql("update offers set status='EXPIRED' where order_id=? and status='PENDING' and expires_at<=clock_timestamp()").param(order).update()>0) {
                attempt(order,"EXPIRED"); retry(order,0);
            }
        }
    }
    public List<Map<String,Object>> pending(UUID rider) {
        return db.sql("""
            select id offer_id,order_id,expires_at from offers where rider_id=? and status='PENDING' and expires_at>clock_timestamp()
            order by expires_at limit 100
            """).param(rider).query().listOfRows();
    }
}
