package live.tomato.admin;
import java.util.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import live.tomato.common.Actor;
import live.tomato.tracking.TrackingService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
class OperationsController {
    final JdbcClient db;
    private final TrackingService tracking;
    OperationsController(JdbcClient db,TrackingService tracking) { this.db=db; this.tracking=tracking; }
    @GetMapping("/admin/orders/{id}/delay")
    TrackingService.DelayReport delay(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        return tracking.delayForOperations(Actor.from(jwt),id);
    }
    @GetMapping("/notifications") List<Map<String,Object>> notifications(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="0") int page) {
        return db.sql("select id,order_id,kind,at,is_read from notifications where user_id=? order by id desc limit 100 offset ?")
            .params(Actor.from(jwt).id(),Math.max(0L,page)*100).query().listOfRows();
    }
    @PostMapping("/notifications/{id}/read") void read(@AuthenticationPrincipal Jwt jwt,@PathVariable long id) {
        db.sql("update notifications set is_read=true where id=? and user_id=?").params(id,Actor.from(jwt).id()).update();
    }
    record Enabled(@NotNull Boolean enabled) {}
    @PutMapping("/admin/users/{id}/enabled") @Transactional public void enable(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@Valid @RequestBody Enabled body) {
        if(id.equals(Actor.from(jwt).id())) throw new ResponseStatusException(CONFLICT,"Cannot change own administrative access");
        if(db.sql("update accounts set enabled=? where id=?").params(body.enabled,id).update()==0) throw new ResponseStatusException(NOT_FOUND,"Unknown user");
        if(!body.enabled) {
            // New kitchen work and rider acceptances take a shared account lock.
            // Read after the update so we see any work committed while waiting.
            boolean responsible=db.sql("""
                select exists(
                    select 1 from orders where restaurant_id=? and status in ('PLACED','ACCEPTED')
                    union all select 1 from assignments where rider_id=? and completed_at is null
                )
                """).params(id,id).query(Boolean.class).single();
            if(responsible) throw new ResponseStatusException(CONFLICT,"Account has unfinished fulfilment work");
            db.sql("delete from sessions where account_id=?").param(id).update();
        }
        db.sql("insert into admin_audit(actor,target,enabled) values(?,?,?)").params(Actor.from(jwt).id(),id,body.enabled).update();
    }
    @GetMapping("/admin/stats") Map<String,Object> stats() {
        return db.sql("""
            select (select count(*) from orders) orders,(select count(*) from assignments) assignments,
            (select count(*) from offers where status='EXPIRED') expired,(select count(*) from offers where status='REJECTED') rejected,
            (select count(*) from outbox) dispatch_backlog,(select count(*) from riders where active>capacity) capacity_violations
            """).query().singleRow();
    }
    @GetMapping("/admin/{resource}") List<Map<String,Object>> operations(@PathVariable String resource,@RequestParam(defaultValue="0") int page,
            @RequestParam(required=false) Long before) {
        if(before!=null) {
            if(page!=0 || before<=0) throw new ResponseStatusException(BAD_REQUEST,"Use page or a positive before ID");
            String table=switch(resource) {
                case "attempts" -> "dispatch_attempts";
                case "failed-jobs" -> "failed_dispatch_jobs";
                case "audit" -> "admin_audit";
                default -> throw new ResponseStatusException(BAD_REQUEST,"Cursor unavailable for this resource");
            };
            return db.sql("select * from "+table+" where id<? order by id desc limit 100").param(before).query().listOfRows();
        }
        String sql=switch(resource) {
            case "users" -> "select id,name,role,enabled from accounts order by created_at desc,id";
            case "customers" -> "select id,name,enabled from accounts where role='CUSTOMER' order by created_at desc,id";
            case "restaurants" -> "select * from restaurants order by id";
            case "riders" -> "select * from riders order by id";
            case "orders" -> "select id,customer_id,restaurant_id,status,total from orders order by created_at desc,id";
            case "offers" -> "select * from offers order by created_at desc,id";
            case "pending-offers" -> "select * from offers where status='PENDING' and expires_at>now() order by expires_at,id";
            case "expired-offers" -> "select * from offers where status='EXPIRED' order by expires_at desc,id";
            case "active-deliveries" -> "select * from assignments where completed_at is null order by assigned_at desc,order_id";
            case "completed-deliveries" -> "select * from assignments where completed_at is not null order by completed_at desc,order_id";
            case "payment-reviews" -> "select * from payment_reviews order by order_id";
            case "payments" -> "select * from payments order by order_id";
            case "attempts" -> "select * from dispatch_attempts order by id desc";
            case "failed-jobs" -> "select * from failed_dispatch_jobs order by id desc";
            case "deliveries" -> "select * from assignments order by assigned_at desc,order_id";
            case "audit" -> "select * from admin_audit order by id desc";
            default -> throw new ResponseStatusException(NOT_FOUND,"Unknown operational resource");
        };
        return db.sql(sql+" limit 100 offset ?").param(Math.max(0L,page)*100).query().listOfRows();
    }
}
