package live.tomato.order;
import java.util.*;
import jakarta.validation.Valid;
import live.tomato.common.Actor;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;

@RestController
@RequestMapping("/api/orders")
class OrderController {
    final OrderService orders;
    final live.tomato.tracking.TrackingService tracking;
    OrderController(OrderService orders,live.tomato.tracking.TrackingService tracking) { this.orders=orders; this.tracking=tracking; }
    @PostMapping OrderService.Created create(@AuthenticationPrincipal Jwt jwt,@RequestHeader("Idempotency-Key") String key,@Valid @RequestBody OrderService.Create body) {
        return orders.create(Actor.from(jwt),key,body);
    }
    @GetMapping("/{id}") Map<String,Object> details(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        Actor actor=Actor.from(jwt);
        var view=orders.details(actor,id);
        if(actor.role().equals("CUSTOMER")) view.put("eta_minutes",tracking.etaForDetails(view));
        return view;
    }
    @GetMapping List<Map<String,Object>> list(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="") String status,
            @RequestParam(required=false) UUID after) {
        return orders.list(Actor.from(jwt),page,status,after);
    }
    @PostMapping("/{id}/status") void status(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@Valid @RequestBody OrderService.Change change) {
        orders.change(Actor.from(jwt),id,change);
    }
}
