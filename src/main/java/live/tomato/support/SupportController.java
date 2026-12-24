package live.tomato.support;
import live.tomato.common.Actor;
import live.tomato.tracking.TrackingService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
class SupportController {
    record Question(@NotNull UUID order_id,@NotBlank @Size(max=1000) String question) {}
    record Answer(String answer,String tool,boolean fallback,String provider,String fallback_reason) {}
    private final TrackingService tracking;
    private final ToolSelector selector;

    SupportController(TrackingService tracking,ToolSelector selector) {
        this.tracking=tracking;
        this.selector=selector;
    }

    @PostMapping("/api/support/ask") Answer ask(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Question question) {
        Actor actor=Actor.from(jwt);
        var facts=tracking.snapshot(actor,question.order_id);
        var selected=selector.select(actor.id(),question.question);
        boolean fallback=selected.reason()!=null;
        String tool=fallback?localLookup(question.question):selected.tool();
        String eta=facts.eta_minutes()==null?"The ETA is unavailable.":"The straight-line travel estimate including handling time is "+facts.eta_minutes()+" minutes.";
        String answer=switch(tool) {
            case "eta" -> eta;
            case "payment" -> "The payment status is "+facts.payment_status()+".";
            case "rider_status" -> Set.of("DELIVERED","CANCELLED").contains(facts.status())?"The order is closed.":
                facts.rider_id()==null?"A rider has not accepted this order.":
                "A rider accepted this order. "+(facts.rider_online()==null?"Current availability is unavailable.":facts.rider_online()?"The rider is online.":"The rider is offline.");
            case "rider_location" -> facts.rider_location()==null?"Current rider coordinates are unavailable.":
                "The rider reported "+facts.rider_location().latitude()+", "+facts.rider_location().longitude()+" at "+facts.rider_location().timestamp()+".";
            case "delay" -> facts.delay()+".";
            default -> "The order is "+facts.status()+". "+facts.delay()+". "+eta;
        };
        org.slf4j.LoggerFactory.getLogger(getClass()).info("Support lookup tool={}",tool);
        return new Answer(answer,tool,fallback,fallback?"local":selector.provider(),selected.reason());
    }
    private static String localLookup(String question) {
        var allowed=ToolProtocol.allowed(ToolSelector.intent(question));
        if(allowed.size()==1) return allowed.getFirst();
        String q=question.toLowerCase(Locale.ROOT);
        if(q.contains("payment") || q.contains("paid")) return "payment";
        if(q.contains("rider") || q.contains("driver")) {
            if(q.contains("where") || q.contains("location")) return "rider_location";
            if(q.contains("accepted") || q.contains("online")) return "rider_status";
        }
        return "summary";
    }
}
