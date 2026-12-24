package live.tomato.dispatch;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import live.tomato.rider.Locations;
import static live.tomato.tracking.TrackingService.distance;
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
    private final Map<UUID,CountDownLatch> waiting=new ConcurrentHashMap<>();
    private final int maxWaitSeconds;
    DispatchService(JdbcClient db,Locations locations,
            @org.springframework.beans.factory.annotation.Value("${DISPATCH_MAX_WAIT_SECONDS:900}") int maxWaitSeconds) {
        if(maxWaitSeconds<1) throw new IllegalArgumentException("DISPATCH_MAX_WAIT_SECONDS must be positive");
        this.db=db;
        this.locations=locations;
        this.maxWaitSeconds=maxWaitSeconds;
    }
    private void retry(UUID order,int seconds) {
        // A fast consumer can finish before the relay removes the original outbox row.
        db.sql("""
            insert into outbox(order_id,due) values(?,now()+make_interval(secs=>?))
            on conflict(order_id) do update set due=excluded.due,claim_id=null
            """)
            .params(order,seconds).update();
    }
    private void attempt(UUID order,String reason) {
        attempt(order,reason,false);
    }
    private void attempt(UUID order,String reason,boolean surge) {
        db.sql("insert into dispatch_attempts(order_id,reason,surge) values(?,?,?)").params(order,reason,surge).update();
        logAttempt(order,reason);
    }
    private void logAttempt(UUID order,String reason) {
        live.tomato.common.Committed.run(()->org.slf4j.LoggerFactory.getLogger(getClass()).atInfo().addKeyValue("order_id",order).addKeyValue("result",reason).log("Dispatch attempt"));
    }
    @Transactional
    public void search(UUID order) {
        var o=db.sql("select status,restaurant_id,pickup_lat,pickup_lng from orders where id=? for update").param(order).query().singleRow();
        if(!"READY".equals(o.get("status"))) return;
        // Use a fresh snapshot after the order lock. A competing worker may have
        // committed an assignment, offer or terminal failure while we waited.
        if(blockedOrExpired(order)) return;
        boolean surge=false;
        for(int pass=0;pass<2;pass++) {
            var selection=selectRider(order,o);
            surge=(boolean)selection.get("surge");
            UUID rider=(UUID)selection.get("rider");
            if(rider!=null && offer(order,rider,surge)) return;
            // Refresh both snapshots once if the slot vanished or all candidates were locked.
            if(!(boolean)selection.get("has_slots")) break;
        }
        attempt(order,"NO_ELIGIBLE_RIDER",surge);
        retry(order,surge?3:15);
    }
    private boolean blockedOrExpired(UUID order) {
        var overdue=db.sql("""
            select coalesce((select retried_at from dispatch_recoveries where order_id=o.id
                             order by failure_id desc limit 1),o.updated_at)
                   + make_interval(secs=>?) <= clock_timestamp()
            from orders o where id=?
              and not exists(select 1 from assignments where order_id=o.id)
              and not exists(select 1 from offers where order_id=o.id and status='PENDING')
              and not exists(select 1 from failed_dispatch_jobs where order_id=o.id)
            """).params(maxWaitSeconds,order).query(Boolean.class).optional();
        if(overdue.isEmpty()) return true;
        if(overdue.get()) {
            db.sql("delete from outbox where order_id=?").param(order).update();
            archive(order,"DISPATCH_TIMEOUT");
            return true;
        }
        return false;
    }

    // Independent of Redis, broker delivery and relay leases. Recheck after locking
    // because retry, acceptance and closure can have committed since the scan began.
    @Scheduled(scheduler="sweepScheduler",fixedDelay=5000)
    @Transactional
    public void expireDispatchWindows() {
        var candidates=db.sql("""
            select o.id from orders o
            where o.status='READY' and o.updated_at<=now()-make_interval(secs=>:seconds)
              and not exists(select 1 from dispatch_recoveries d where d.order_id=o.id
                             and d.retried_at>now()-make_interval(secs=>:seconds))
              and not exists(select 1 from assignments a where a.order_id=o.id)
              and not exists(select 1 from offers f where f.order_id=o.id and f.status='PENDING')
              and not exists(select 1 from failed_dispatch_jobs j where j.order_id=o.id)
            order by o.updated_at,o.id limit 100 for update of o skip locked
            """).param("seconds",maxWaitSeconds).query(UUID.class).list();
        candidates.forEach(this::blockedOrExpired);
    }

    // Called under the order lock after checking eligibility for archival.
    void archive(UUID order,String reason) {
        db.sql("insert into failed_dispatch_jobs(order_id) values(?)").param(order).update();
        attempt(order,reason);
        db.sql("insert into notifications(user_id,order_id,kind) select customer_id,id,'DISPATCH_FAILURE' from orders where id=?")
            .param(order).update();
    }
    private Map<String,Object> selectRider(UUID order,Map<String,Object> o) {
        double lat=(double)o.get("pickup_lat"),lng=(double)o.get("pickup_lng");
        UUID shop=(UUID)o.get("restaurant_id");
        var nearby=locations.nearest(lat,lng);
        var choice=selectRider(order,shop,nearby);
        // More supply can only lower pressure. Defer locking on possible surge until
        // the full search, also used if the nearest group has no eligible rider.
        // Grow the prefix geometrically. Never discard a farther eligible rider
        // or declare surge until all potential supply has been counted.
        for(int limit=256;nearby.truncated() && choice.get("rider")==null;limit=limit>=4096?0:limit*4) {
            nearby=locations.ranked(lat,lng,limit);
            choice=selectRider(order,shop,nearby);
        }
        return choice;
    }
    private Map<String,Object> selectRider(UUID order,UUID shop,Locations.Ranked ranked) {
        // Demand is restaurant-local. A pending offer already consumes a potential slot.
        return db.sql("""
                with supply as materialized (
                    select r.id,c.distance,c.rank,r.capacity-r.active-f.slots slots
                    from unnest(string_to_array(?,',')::uuid[],string_to_array(?,',')::float8[])
                        with ordinality as c(id,distance,rank)
                    join riders r on r.id=c.id join accounts a on a.id=r.id
                    cross join lateral (
                        select count(*) slots from offers
                        where rider_id=r.id and status='PENDING' and expires_at>statement_timestamp()
                    ) f
                    where r.available and a.enabled and r.active<r.capacity
                      and a.evaluation_run is not distinct from (select evaluation_run from accounts where id=?)
                ), pressure as (
                    select count(*)>greatest(1,coalesce((select sum(slots) from supply where slots>0),0)) surge
                    from orders o where o.restaurant_id=? and o.status='READY'
                    and not exists(select 1 from assignments a where a.order_id=o.id)
                    and not exists(select 1 from offers f where f.order_id=o.id and f.status='PENDING')
                    and not exists(select 1 from failed_dispatch_jobs j where j.order_id=o.id)
                )
                select p.surge,exists(select 1 from supply where slots>0) has_slots,(
                    select r.id from supply s join riders r on r.id=s.id
                    where (not ? or not p.surge) and s.slots>0 and r.available and r.active<r.capacity
                    and not exists(select 1 from offers where order_id=? and rider_id=r.id)
                    order by s.distance, case when p.surge then s.slots end desc,s.rank
                    limit 1 for update of r skip locked
                ) rider from pressure p
                """).params(ranked.ids(),ranked.distances(),
                    shop,shop,ranked.truncated(),order).query().singleRow();
    }
    private boolean offer(UUID order,UUID rider,boolean surge) {
        // Recheck after acquiring the rider lock in case another search just committed.
        if(locations.isFresh(rider) && db.sql("""
            with offered as (
                insert into offers(id,order_id,rider_id,status)
                select ?,?,r.id,'PENDING' from riders r where r.id=?
                    and r.active+(select count(*) from offers where rider_id=r.id and status='PENDING'
                        and expires_at>clock_timestamp())<r.capacity
                returning rider_id,order_id
            ), recorded as (
                insert into dispatch_attempts(order_id,reason,surge) select order_id,'OFFERED',? from offered
            )
            insert into notifications(user_id,order_id,kind) select rider_id,order_id,'NEW_OFFER' from offered
            """).params(UUID.randomUUID(),order,rider,surge).update()==1) {
            logAttempt(order,"OFFERED");
            live.tomato.common.Committed.run(()->{
                var listener=waiting.get(rider);
                if(listener!=null) listener.countDown();
            });
            return true;
        }
        return false;
    }
    @Transactional
    public void decide(UUID rider,UUID offer,boolean accept) {
        var target=db.sql("""
            select o.id,f.status='PENDING' and f.expires_at>clock_timestamp() live
            from offers f join orders o on o.id=f.order_id
            where f.id=? and f.rider_id=? for update of o
            """).params(offer,rider).query().listOfRows().stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown offer"));
        UUID order=(UUID)target.get("id");
        // Fast rejection only. The conditional update below still checks the clock
        // after acquiring capacity, including time spent waiting for the rider lock.
        if(!Boolean.TRUE.equals(target.get("live")))
            throw new ResponseStatusException(CONFLICT,"Offer expired or already resolved");
        if(accept) {
            if(db.sql("select id from accounts where id=? and enabled for share")
                    .param(rider).query(UUID.class).optional().isEmpty())
                throw new ResponseStatusException(CONFLICT,"Rider disabled");
            int active=db.sql("""
                update riders set active=active+1 where id=? and available and active<capacity
                returning active
                """).param(rider).query(Integer.class).optional().orElse(0);
            if(active==0 || !locations.isFresh(rider)) throw new ResponseStatusException(CONFLICT,"Rider offline or capacity exhausted");
            int changed=db.sql("""
                with accepted as (
                    update offers set status='ACCEPTED'
                    where id=? and status='PENDING' and expires_at>clock_timestamp()
                    returning order_id,rider_id
                ), assigned as (
                    insert into assignments(order_id,rider_id) select order_id,rider_id from accepted returning order_id
                ), load_at_acceptance as (
                    insert into assignment_load(order_id,occupied,capacity)
                    select a.order_id,1+(select count(*) from assignments d
                        where d.rider_id=r.id and d.completed_at is null),r.capacity
                    from assigned a join riders r on r.id=?
                ), recorded as (
                    insert into dispatch_attempts(order_id,reason) select order_id,'ASSIGNED' from assigned
                )
                insert into notifications(user_id,order_id,kind)
                select o.customer_id,o.id,'RIDER_ASSIGNED' from orders o join assigned a on a.order_id=o.id
                """).params(offer,rider).update();
            if(changed!=1) throw new ResponseStatusException(CONFLICT,"Offer expired or already resolved");
            if(active>1) pairAtPickup(order,rider);
            logAttempt(order,"ASSIGNED");
        } else {
            if(db.sql("update offers set status='REJECTED' where id=? and status='PENDING' and expires_at>clock_timestamp()")
                .param(offer).update()!=1) throw new ResponseStatusException(CONFLICT,"Offer expired or already resolved");
            retry(order,0);
            attempt(order,"REJECTED");
        }
    }
    private record Pair(UUID first,UUID second,double extraKm) {}
    // Acceptance already holds the rider lock. Skip pickups being changed by another transaction.
    private void pairAtPickup(UUID order,UUID rider) {
        var choices=db.sql("""
            select b.id,a.pickup_lat,a.pickup_lng,a.latitude,a.longitude,b.latitude lat2,b.longitude lng2
            from orders a join orders b on b.restaurant_id=a.restaurant_id
                and b.pickup_lat=a.pickup_lat and b.pickup_lng=a.pickup_lng
            join assignments d on d.order_id=b.id
            where a.id=? and b.id<>a.id and a.status='READY' and b.status='READY'
                and d.rider_id=? and d.completed_at is null and d.route_id is null
            order by d.assigned_at,b.id for update of b skip locked
            """).params(order,rider).query((rs,n)->{
                double lat=rs.getDouble("latitude"), lng=rs.getDouble("longitude");
                double lat2=rs.getDouble("lat2"), lng2=rs.getDouble("lng2");
                double fromLat=rs.getDouble("pickup_lat"), fromLng=rs.getDouble("pickup_lng");
                double a=distance(fromLat,fromLng,lat,lng), b=distance(fromLat,fromLng,lat2,lng2);
                double between=distance(lat,lng,lat2,lng2);
                UUID other=rs.getObject("id",UUID.class);
                double extra=Math.min(a,b)+between-Math.max(a,b);
                return new Pair(a<b?order:other,a<b?other:order,between<=2?extra:Double.POSITIVE_INFINITY);
            }).list();
        choices.stream().filter(p->p.extraKm()<=1).min(Comparator.comparingDouble(Pair::extraKm)).ifPresent(pair->{
            int changed=db.sql("""
                update assignments set route_id=?,drop_sequence=case when order_id=? then 1 else 2 end
                where rider_id=? and order_id in (?,?) and completed_at is null and route_id is null
                """).params(UUID.randomUUID(),pair.first(),rider,pair.first(),pair.second()).update();
            if(changed!=2) throw new IllegalStateException("Incomplete delivery route");
        });
    }
    // Recover stranded orders after a restart or a lost broker delivery. Leave terminal
    // failures for operator review and allow recently published messages time to arrive.
    @Scheduled(scheduler="sweepScheduler",fixedDelay=30000) @Transactional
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
    @Scheduled(scheduler="sweepScheduler",fixedDelay=750) @Transactional
    public void expire() {
        var expired=db.sql("""
            with due as materialized (
                select o.id,f.id offer_id from orders o join offers f on f.order_id=o.id
                where f.status='PENDING' and f.expires_at<=statement_timestamp()
                order by f.expires_at,f.id limit 100 for update of o skip locked
            ), expired as (
                update offers f set status='EXPIRED' from due
                where f.id=due.offer_id and f.status='PENDING' and f.expires_at<=clock_timestamp()
                returning f.order_id
            ), recorded as (
                insert into dispatch_attempts(order_id,reason)
                select order_id,'EXPIRED' from expired
            )
            insert into outbox(order_id,due) select order_id,now() from expired
            on conflict(order_id) do update set due=excluded.due,claim_id=null returning order_id
            """).query(UUID.class).list();
        expired.forEach(order->logAttempt(order,"EXPIRED"));
    }
    public List<Map<String,Object>> waitForOffer(UUID rider) throws InterruptedException {
        // Register before reading so an offer cannot land between the query and the wait.
        var listener=new CountDownLatch(1);
        if(waiting.putIfAbsent(rider,listener)!=null) return pending(rider);
        try {
            var offers=pending(rider);
            if(!offers.isEmpty()) return offers;
            listener.await(15,TimeUnit.SECONDS);
            return pending(rider);
        } finally {
            waiting.remove(rider,listener);
        }
    }
    public List<Map<String,Object>> pending(UUID rider) {
        return db.sql("""
            select id offer_id,order_id,expires_at from offers where rider_id=? and status='PENDING' and expires_at>statement_timestamp()
            order by expires_at limit 100
            """).param(rider).query().listOfRows();
    }
}
