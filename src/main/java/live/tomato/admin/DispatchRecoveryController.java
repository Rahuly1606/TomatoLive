package live.tomato.admin;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import live.tomato.common.Actor;
import live.tomato.dispatch.DispatchActivity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
class DispatchRecoveryController {
    private final JdbcClient db;

    private final DispatchActivity activity;
    DispatchRecoveryController(JdbcClient db,DispatchActivity activity) {
        this.activity=activity;
        this.db=db;
    }

    record Closure(@NotBlank String expected_status,@NotNull UUID responsible_id,
                   @NotBlank @Size(max=500) String reason) {}

    @PostMapping("/api/admin/orders/{id}/close")
    @Transactional
    public void close(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@Valid @RequestBody Closure request) {
        Actor admin=Actor.from(jwt);
        admin.require("ADMIN");
        String status=db.sql("select status from orders where id=? for update").param(id).query(String.class)
            .optional().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
        if(!status.equals(request.expected_status())) throw new ResponseStatusException(CONFLICT,"Order stage changed");

        // Inspect the assignment in a fresh snapshot after acquiring the order lock.
        int recorded=db.sql("""
            insert into fulfilment_closures(order_id,actor,responsible_id,previous_status,reason,assignment,failure)
            select o.id,?,?,o.status,?,to_jsonb(a),to_jsonb(f)
            from orders o left join assignments a on a.order_id=o.id
            left join failed_dispatch_jobs f on f.order_id=o.id
            where o.id=? and coalesce(a.rider_id,o.restaurant_id)=?
              and (o.status in ('PLACED','ACCEPTED')
                   or (o.status in ('READY','PICKED_UP') and a.rider_id is not null and a.completed_at is null)
                   or (o.status='READY' and f.id is not null))
            """).params(admin.id(),request.responsible_id(),request.reason(),id,request.responsible_id()).update();
        if(recorded!=1) throw new ResponseStatusException(CONFLICT,"Order is not eligible for operator closure");
        db.sql("""
            with released as (delete from assignments where order_id=? returning rider_id)
            update riders set active=active-1 from released where riders.id=released.rider_id
            """).param(id).update();
        db.sql("delete from failed_dispatch_jobs where order_id=?").param(id).update();
        db.sql("delete from outbox where order_id=?").param(id).update();
        db.sql("update orders set status='CANCELLED',updated_at=clock_timestamp() where id=?").param(id).update();
        db.sql("insert into order_history(order_id,status,reason) values(?,'CANCELLED','Closed by operations')").param(id).update();
        db.sql("""
            insert into notifications(user_id,order_id,kind)
            select customer_id,id,'CANCELLED' from orders where id=?
            union select responsible_id,order_id,'CANCELLED' from fulfilment_closures where order_id=?
            """).params(id,id).update();
    }

    @PostMapping("/api/admin/failed-jobs/{failureId}/retry")
    @Transactional
    public void retry(@AuthenticationPrincipal Jwt jwt,@PathVariable long failureId) {
        Actor admin=Actor.from(jwt);
        admin.require("ADMIN");
        UUID order=db.sql("""
            select order_id from failed_dispatch_jobs where id=?
            union all select order_id from dispatch_recoveries where failure_id=?
            """).params(failureId,failureId).query(UUID.class).optional()
            .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown dispatch failure"));
        String status=db.sql("select status from orders where id=? for update").param(order).query(String.class).single();
        if(!"READY".equals(status)) throw new ResponseStatusException(CONFLICT,"Order is no longer ready");

        // Claim only this incident. A replay must never resolve a later failure of the same order.
        int claimed=db.sql("""
            with claimed as (
                delete from failed_dispatch_jobs where id=? and order_id=?
                  and not exists(select 1 from assignments where order_id=?)
                  and not exists(select 1 from offers where order_id=? and status='PENDING')
                  and not exists(select 1 from outbox where order_id=?)
                returning id,order_id,at
            )
            insert into dispatch_recoveries(failure_id,order_id,failed_at,actor)
            select id,order_id,at,? from claimed
            """).params(failureId,order,order,order,order,admin.id()).update();
        if(claimed!=1) throw new ResponseStatusException(CONFLICT,"Failure resolved or dispatch already active");
        db.sql("insert into dispatch_attempts(order_id,reason) values(?,'ADMIN_RETRY')").param(order).update();
        db.sql("insert into outbox(order_id) values(?)").param(order).update();
        activity.wakeAfterCommit();
    }
}
