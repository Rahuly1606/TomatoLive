package live.tomato.support;
import live.tomato.common.Actor;
import live.tomato.tracking.TrackingService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import tools.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
class SupportController {
    record Question(@NotNull UUID order_id,@NotBlank @Size(max=1000) String question) {}
    record Answer(String answer,String tool,boolean fallback,String provider,String fallback_reason) {}
    private record Selection(String tool,String reason) {
        static Selection local(String reason) { return new Selection("summary",reason); }
    }
    private final TrackingService tracking;
    private final ObjectMapper json;
    private final String key,model;
    @Value("${GROQ_API_KEY:}") String groqKey="";
    @Value("${GROQ_MODEL:openai/gpt-oss-20b}") String groqModel="openai/gpt-oss-20b";
    private final HttpClient client;
    private final java.util.concurrent.atomic.AtomicLong resumeAt=new java.util.concurrent.atomic.AtomicLong();
    private static final List<String> NAMES=List.of("order_status","rider_status","rider_location","eta","delay","payment");
    private final ProviderBudget budget;
    private final java.util.concurrent.Semaphore calls=new java.util.concurrent.Semaphore(8);
    SupportController(TrackingService tracking,ObjectMapper json,HttpClient client,ProviderBudget budget,@Value("${OPENAI_API_KEY:}") String key,@Value("${OPENAI_MODEL:gpt-4.1-mini}") String model) {
        this.budget=budget;
        this.tracking=tracking;this.json=json;this.client=client;this.key=key;this.model=model;
    }
    @PostMapping("/api/support/ask") Answer ask(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Question question) {
        Actor actor=Actor.from(jwt);
        var facts=tracking.snapshot(actor,question.order_id);
        var selected=select(actor.id(),question.question);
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
        return new Answer(answer,tool,fallback,fallback?"local":groqKey.isBlank()?"openai":"groq",selected.reason());
    }
    private static String localLookup(String question) {
        String q=question.toLowerCase(Locale.ROOT);
        if(q.contains("payment") || q.contains("paid")) return "payment";
        if(q.contains("rider") || q.contains("driver")) {
            if(q.contains("where") || q.contains("location")) return "rider_location";
            if(q.contains("accepted") || q.contains("online")) return "rider_status";
        }
        return "summary";
    }
    private static String description(String name) {
        return switch(name) {
            case "rider_status" -> "Whether a rider accepted the delivery, is assigned or is online.";
            case "rider_location" -> "Most recent rider coordinates and GPS time.";
            case "payment" -> "Payment confirmation or payment failure.";
            case "eta" -> "Arrival time or minutes remaining.";
            case "delay" -> "Why the order is late or still awaiting assignment.";
            default -> "General order progress, pickup and delivery stage. For rider acceptance use rider_status.";
        };
    }
    // Providers receive only words from this fixed vocabulary. Addresses, IDs,
    // names and other free text stay out of the outbound message.
    private static final Set<String> INTENT_WORDS=Set.of("where","when","why","how","much","long","time","remains",
        "remaining","minutes","until","arrival","arrive","eta","delivery","delivered","order","stage","status",
        "progress","late","delay","delayed","rider","driver","assigned","accepted","online","offline","location",
        "now","payment","paid","succeeded","failed","received","pickup","picked","up","restaurant","ready");
    static String intent(String question) {
        return Arrays.stream(question.toLowerCase(Locale.ROOT).split("[^a-z]+"))
            .filter(INTENT_WORDS::contains).distinct().collect(java.util.stream.Collectors.joining(" "));
    }
    private Selection select(UUID customer,String question) {
        boolean groq=!groqKey.isBlank();
        if(!groq && key.isBlank()) return Selection.local("not_configured");
        if(System.currentTimeMillis()<resumeAt.get()) return Selection.local("rate_limited");
        String keywords=intent(question);
        if(keywords.isEmpty()) return Selection.local("no_valid_tool");
        if(!calls.tryAcquire()) return Selection.local("rate_limited");
        try {
            if(!budget.reserve(customer)) return Selection.local("rate_limited");
            return requestTool(groq,keywords);
        } finally { calls.release(); }
    }
    private Selection requestTool(boolean groq,String question) {
        String credential=(groq?groqKey:key).strip().replaceFirst("^Bearer\\s+","").strip();
        if(credential.length()>1 && ((credential.startsWith("\"") && credential.endsWith("\"")) ||
                (credential.startsWith("'") && credential.endsWith("'"))))
            credential=credential.substring(1,credential.length()-1).strip();
        if(credential.isEmpty() || credential.chars().anyMatch(c->c<33 || c>126)) return Selection.local("invalid_configuration");
        var schema=Map.of("type","object","properties",Map.of(),"required",List.of(),"additionalProperties",false);
        var tools=NAMES.stream().map(name->Map.of("type","function","name",name,"description",description(name),"parameters",schema,"strict",true)).toList();
        try {
            Object payload;
            if(groq) {
                var functions=NAMES.stream().map(name->Map.of("type","function","function",
                    Map.of("name",name,"description",description(name),"parameters",Map.of("type","object","properties",Map.of())))).toList();
                payload=Map.of("model",groqModel.strip(),"messages",List.of(
                    Map.of("role","system","content","Call exactly one matching lookup tool with no arguments. Never answer directly."),
                    Map.of("role","user","content",question)),
                    "tools",functions,"tool_choice","required","reasoning_effort","low");
            } else {
                payload=Map.of("model",model,"store",false,"input",question,"tools",tools,"tool_choice","required","parallel_tool_calls",false);
            }
            var endpoint=groq?"https://api.groq.com/openai/v1/chat/completions":"https://api.openai.com/v1/responses";
            var request=HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(6))
                .header("Authorization","Bearer "+credential).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()==429) {
                var error=json.readTree(response.body()).path("error");
                boolean exhausted="insufficient_quota".equals(error.path("type").asText())
                    || Set.of("insufficient_quota","credit_balance_exhausted").contains(error.path("code").asText());
                long seconds=exhausted?900:60;
                if(response.headers()!=null) {
                    var retry=response.headers().firstValue("Retry-After").orElse("");
                    if(retry.matches("[0-9]{1,8}")) seconds=Math.max(exhausted?900:1,Long.parseLong(retry));
                }
                resumeAt.accumulateAndGet(System.currentTimeMillis()+seconds*1000,Math::max);
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Support provider {}. Pausing calls for {} seconds",
                    exhausted?"quota exhausted":"rate limited",seconds);
                return Selection.local("rate_limited");
            }
            if(response.statusCode()!=200) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Support provider returned HTTP {}",response.statusCode());
                return Selection.local(switch(response.statusCode()) {
                    case 401 -> "authentication_failed";
                    case 403 -> "access_denied";
                    case 400,404,422 -> "request_rejected";
                    default -> "provider_unavailable";
                });
            }
            var result=json.readTree(response.body());
            if(groq) {
                var call=result.at("/choices/0/message/tool_calls/0");
                var name=call.at("/function/name").asText();
                return "function".equals(call.path("type").asText()) && NAMES.contains(name)?new Selection(name,null):Selection.local("no_valid_tool");
            }
            for(var output:result.path("output")) {
                String name=output.path("name").asText();
                if("function_call".equals(output.path("type").asText()) && NAMES.contains(name)) return new Selection(name,null);
            }
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
        catch(java.io.IOException | tools.jackson.core.JacksonException ignored) {
            return Selection.local("provider_unavailable");
        }
        return Selection.local("no_valid_tool");
    }
}
