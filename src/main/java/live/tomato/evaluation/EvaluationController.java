package live.tomato.evaluation;
import java.util.*;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import live.tomato.auth.*;
import live.tomato.common.Actor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import live.tomato.rider.Locations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

@RestController
@org.springframework.context.annotation.Profile("!production")
@ConditionalOnProperty(name="tomato.eval-enabled",havingValue="true")
class EvaluationController {
    record Center(@DecimalMin("-84") @DecimalMax("84") double lat,@DecimalMin("-179") @DecimalMax("179") double lng) {}
    record Actors(@Min(0) @Max(100) int riders,@Min(0) @Max(20) int restaurants,@Min(0) @Max(100) int customers,
        @Valid @NotNull Center near,@Min(1) @Max(10) int rider_capacity) {}
    final AuthService auth;
    final JdbcClient db;
    final Locations locations;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    EvaluationController(AuthService auth,JdbcClient db,Locations locations,org.springframework.transaction.PlatformTransactionManager manager) {
        this.auth=auth;
        this.db=db;
        this.locations=locations;
        transactions=new org.springframework.transaction.support.TransactionTemplate(manager);
    }
    private final java.util.concurrent.Semaphore setup=new java.util.concurrent.Semaphore(2);

    @PostMapping("/api/eval/actors") public Map<String,Object> create(@Valid @RequestBody Actors input) {
        if(!setup.tryAcquire()) throw new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"Actor setup busy");
        try {
            var riders=new ArrayList<UUID>();
            var actors=transactions.execute(tx->createAccounts(input,riders));
            // Release the SQL connection before seeding ephemeral GPS.
            for(UUID rider:riders) locations.update(rider,new Locations.Ping(input.near.lat+offset(),input.near.lng+offset(),Instant.now()));
            return actors;
        } finally { setup.release(); }
    }

    private Map<String,Object> createAccounts(Actors input,List<UUID> riders) {
        Map<String,Object> result=new LinkedHashMap<>();
        UUID run=UUID.randomUUID();
        for(var role:List.of(Account.Role.RESTAURANT,Account.Role.CUSTOMER,Account.Role.RIDER)) {
            int count=switch(role) { case RESTAURANT->input.restaurants; case CUSTOMER->input.customers; default->input.riders; };
            List<Map<String,Object>> actors=new ArrayList<>();
            for(int i=0;i<count;i++) {
                var account=auth.createEvaluationSession(role,run);
                var actor=new LinkedHashMap<String,Object>();
                actor.put("id",account.id());actor.put("token",account.token());
                actor.put("refresh_token",account.refresh_token());
                if(role==Account.Role.RIDER) {
                    actor.put("capacity",input.rider_capacity);
                    db.sql("insert into riders(id,available,capacity) values(?,true,?)").params(account.id(),input.rider_capacity).update();
                    riders.add(account.id());
                }
                if(role==Account.Role.RESTAURANT) {
                    db.sql("insert into restaurants values(?,'Evaluation restaurant',?,?,true)").params(account.id(),input.near.lat,input.near.lng).update();
                    UUID item=UUID.randomUUID();
                    db.sql("insert into menu_items values(?,?,'Lunch',12000)").params(item,account.id()).update();
                    actor.put("item_id",item);
                }
                actors.add(actor);
            }
            result.put(role.name().toLowerCase(Locale.ROOT)+"s",actors);
        }
        return result;
    }
    private double offset() { return ThreadLocalRandom.current().nextDouble(-0.015,0.015); }
    record Report(@NotEmpty @Size(max=1000) List<@NotNull UUID> orders) {}
    @PostMapping("/api/eval/report") Map<String,Object> report(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Report report) {
        Actor caller=Actor.from(jwt);
        caller.require("CUSTOMER");
        var ids=new HashSet<>(report.orders);
        int visible=db.sql("""
            select count(*) from orders o join accounts owner on owner.id=o.customer_id
            join accounts caller on caller.id=:caller
            where o.id in (:ids) and (owner.id=caller.id or owner.evaluation_run=caller.evaluation_run)
            """).param("caller",caller.id()).param("ids",ids).query(Integer.class).single();
        if(visible!=ids.size()) throw new ResponseStatusException(NOT_FOUND,"Unknown order");
        return db.sql("""
            with selected as (select * from assignments where order_id in (:ids)),
            legacy as (
              select s.* from selected s where not exists(select 1 from assignment_load l where l.order_id=s.order_id)
            ), moments as (
              select rider_id,assigned_at at,1 delta from legacy
              union all select rider_id,completed_at,-1 from legacy where completed_at is not null
            ), workload as (
              select rider_id,sum(delta) over(partition by rider_id order by at,delta rows unbounded preceding) used from moments
            )
            select (select count(*) from assignment_load where order_id in (:ids) and occupied>capacity)
                 + (select count(*) from workload w join riders r on r.id=w.rider_id where w.used>r.capacity) capacity_violations,
            (select count(*)-count(distinct order_id) from selected) duplicate_assignments,
            (select count(*) from offers where order_id in (:ids) and status='EXPIRED') expired_offers,
            (select count(*) from offers where order_id in (:ids) and status='REJECTED') rejected_offers,
            (select avg(extract(epoch from f.first_offer-h.at)) from
                (select order_id,min(created_at) first_offer from offers where order_id in (:ids) group by order_id) f
                join order_history h on h.order_id=f.order_id and h.status='READY') mean_dispatch_seconds,
            (select avg(extract(epoch from s.assigned_at-h.at)) from selected s join order_history h on h.order_id=s.order_id and h.status='READY') mean_assignment_seconds,
            (select count(*) from dispatch_attempts where order_id in (:ids) and reason='QUEUE_FAILURE') queue_processing_failures
            """).param("ids",report.orders).query().singleRow();
    }
}
