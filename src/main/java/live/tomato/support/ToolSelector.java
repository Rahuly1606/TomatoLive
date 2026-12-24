package live.tomato.support;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Select a read-only lookup. Only the controller can load and render order facts. */
@Service
final class ToolSelector {
    record Selection(String tool,String reason) {
        static Selection local(String reason) { return new Selection("summary",reason); }
    }

    private final ObjectMapper json;
    private final HttpClient client;
    private final ProviderBudget budget;
    private final AtomicLong resumeAt=new AtomicLong();
    private final Semaphore calls=new Semaphore(8);
    private final ToolProtocol protocol;
    private final String key;
    private final String model;

    ToolSelector(ObjectMapper json,HttpClient client,ProviderBudget budget,
                 @Value("${OPENAI_API_KEY:}") String openAiKey,
                 @Value("${OPENAI_MODEL:gpt-4.1-mini}") String openAiModel,
                 @Value("${GROQ_API_KEY:}") String groqKey,
                 @Value("${GROQ_MODEL:openai/gpt-oss-20b}") String groqModel) {
        this.json=json;
        this.client=client;
        this.budget=budget;
        boolean groq=!groqKey.isBlank();
        protocol=groq?ToolProtocol.GROQ:ToolProtocol.OPENAI;
        key=groq?groqKey:openAiKey;
        model=groq?groqModel.strip():openAiModel;
    }

    String provider() {
        return protocol.name().toLowerCase(Locale.ROOT);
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
    Selection select(UUID customer,String question) {
        if(key.isBlank()) return Selection.local("not_configured");
        if(System.currentTimeMillis()<resumeAt.get()) return Selection.local("rate_limited");
        String keywords=intent(question);
        if(keywords.isEmpty()) return Selection.local("no_valid_tool");
        if(!calls.tryAcquire()) return Selection.local("rate_limited");
        try {
            if(!budget.reserve(customer)) return Selection.local("rate_limited");
            return requestTool(keywords);
        } finally { calls.release(); }
    }
    private Selection requestTool(String question) {
        String credential=key.strip().replaceFirst("^Bearer\\s+","").strip();
        if(credential.length()>1 && ((credential.startsWith("\"") && credential.endsWith("\"")) ||
                (credential.startsWith("'") && credential.endsWith("'"))))
            credential=credential.substring(1,credential.length()-1).strip();
        if(credential.isEmpty() || credential.chars().anyMatch(c->c<33 || c>126)) return Selection.local("invalid_configuration");
        try {
            var payload=protocol.payload(model,question);
            var request=HttpRequest.newBuilder(URI.create(protocol.endpoint)).timeout(Duration.ofSeconds(6))
                .header("Authorization","Bearer "+credential)
                .header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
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
            String name=protocol.tool(json.readTree(response.body()));
            if(name==null || !ToolProtocol.allowed(question).contains(name))
                return Selection.local("no_valid_tool");
            return new Selection(name,null);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Selection.local("no_valid_tool");
        } catch(java.io.IOException | tools.jackson.core.JacksonException unavailable) {
            return Selection.local("provider_unavailable");
        }
    }
}
