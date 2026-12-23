package live.tomato.dispatch;
import java.util.*;
import live.tomato.common.Actor;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;

@RestController
@RequestMapping("/api/riders/{id}/offers")
class OfferController {
    final DispatchService dispatch;
    OfferController(DispatchService dispatch) { this.dispatch=dispatch; }
    void check(Jwt jwt,UUID id) { Actor a=Actor.from(jwt); a.require("RIDER"); a.self(id); }
    @GetMapping Map<String,?> pending(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,
            @RequestParam(defaultValue="false") boolean waitForOffer) throws InterruptedException {
        check(jwt,id);
        return Map.of("offers",waitForOffer?dispatch.waitForOffer(id):dispatch.pending(id));
    }
    @PostMapping("/{offerId}/accept") void accept(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@PathVariable UUID offerId) { check(jwt,id); dispatch.decide(id,offerId,true); }
    @PostMapping("/{offerId}/reject") void reject(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@PathVariable UUID offerId) { check(jwt,id); dispatch.decide(id,offerId,false); }
}
