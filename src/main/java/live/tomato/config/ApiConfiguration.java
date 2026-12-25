package live.tomato.config;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.media.*;
import java.util.List;
import io.swagger.v3.oas.models.security.*;
import org.springframework.context.annotation.*;

@Configuration
class ApiConfiguration implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer {
    @Override public void addViewControllers(org.springframework.web.servlet.config.annotation.ViewControllerRegistry registry) {
        registry.addRedirectViewController("/", "/docs");
    }
    @Bean java.net.http.HttpClient supportHttpClient() {
        return java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build();
    }
    // Verification needs the original bytes. Swagger should show the JSON a sender signs.
    private static Schema<?> paymentEvent() {
        var type=new StringSchema();
        type.setEnum(List.of("payment.succeeded","payment.failed"));
        var data=new ObjectSchema()
            .addProperty("order_id",new StringSchema().format("uuid"))
            .addProperty("amount",new IntegerSchema().format("int64").example(15600)
                .description("Exact order total in paise"));
        data.setRequired(List.of("order_id","amount"));
        var event=new ObjectSchema()
            .addProperty("id",new StringSchema().minLength(1).maxLength(150).example("event-demo-1"))
            .addProperty("type",type)
            .addProperty("data",data);
        event.setRequired(List.of("id","type","data"));
        return event;
    }

    @Bean OpenAPI api() {
        // Resolve requests against the browser origin even when Render terminates TLS.
        return new OpenAPI().addServersItem(new Server().url("/"))
            .components(new Components().addSecuritySchemes("bearer",new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
            .addSecurityItem(new SecurityRequirement().addList("bearer"));
    }
    @Bean org.springdoc.core.customizers.OpenApiCustomizer contracts() {
        return spec -> {
            var components=spec.getComponents();
            components.addSecuritySchemes("webhookSignature",new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                .in(SecurityScheme.In.HEADER).name("X-Signature"));
            io.swagger.v3.core.converter.ModelConverters.getInstance()
                .read(live.tomato.common.Errors.ErrorBody.class).forEach(components::addSchemas);
            var snapshots=io.swagger.v3.core.converter.ModelConverters.getInstance(true)
                .read(live.tomato.tracking.TrackingService.Snapshot.class);
            Schema<?> snapshot=snapshots.get("Snapshot");
            snapshot.setRequired(new java.util.ArrayList<>(snapshot.getProperties().keySet()));
            for(String field:List.of("rider_id","rider_location","rider_online","eta_minutes")) {
                var nullable=new ComposedSchema();
                nullable.addAnyOfItem((Schema<?>)snapshot.getProperties().get(field));
                nullable.addAnyOfItem(new JsonSchema().types(java.util.Set.of("null")));
                snapshot.addProperty(field,nullable);
            }
            snapshots.forEach((name,schema)->components.getSchemas().putIfAbsent(name,schema));
            Schema<?> state=components.getSchemas().get("RiderState");
            state.setRequired(new java.util.ArrayList<>(state.getProperties().keySet()));
            spec.getPaths().forEach((path,item)->{
                if(!path.startsWith("/api/")) return;
                for(var op:item.readOperations()) {
                    if(java.util.Set.of("/api/auth/register","/api/auth/login","/api/auth/refresh","/api/eval/actors").contains(path))
                        op.setSecurity(java.util.List.of());
                    if(path.equals("/api/eval/actors")) {
                        op.setDescription("Start here for an isolated demo. Keep each role in a separate Swagger tab. "
                            + "Paste only its token in Authorize → bearer. Use the restaurant id and item_id from this batch.");
                        op.getRequestBody().getContent().get("application/json").setExample(java.util.Map.of(
                            "riders",1,"restaurants",1,"customers",1,"rider_capacity",2,
                            "near",java.util.Map.of("lat",16.5062,"lng",80.648)));
                    }
                    if(path.equals("/api/orders") && op==item.getPost())
                        op.setDescription("Use a customer token and real restaurant and menu IDs. Replace the example UUIDs. "
                            + "Use a new Idempotency-Key per order and reuse it for retries. Save the returned id and total for payment.");
                    if(path.equals("/api/riders/{id}/location") && op==item.getPost())
                        op.setDescription("Use the rider token and a fresh UTC timestamp. Send a new location every five seconds. "
                            + "A rider goes offline after 60 seconds without a fresh ping.");
                    if(path.equals("/api/riders/{id}/route"))
                        op.setDescription("Lists active batched stops in delivery order. A single unbatched assignment returns an empty list.");
                    if(path.startsWith("/api/admin/"))
                        op.setDescription("Requires an administrator token. Evaluation actors receive 403. See the README for local admin setup.");
                    if(path.equals("/api/payments/webhook")) {
                        op.setSecurity(java.util.List.of(new SecurityRequirement().addList("webhookSignature")));
                        op.getRequestBody().getContent().get("application/json").setSchema(paymentEvent());
                        op.setDescription("Sign the Unix timestamp, a dot and the exact JSON bytes with HMAC-SHA256. "
                            + "Run `python simulator/sign_payment.py` locally. Paste the first line into X-Signature "
                            + "(`t=<seconds>,v1=<hex digest>`) and the second into the request body without reformatting. "
                            + "An identical, valid replay returns 200 without applying the payment twice. "
                            + "Reusing an event ID with different data returns 409.");
                    }
                    if(path.endsWith("/track")) {
                        var frame=new Schema<>().$ref("#/components/schemas/Snapshot");
                        var retry=new ObjectSchema().addProperty("retry_seconds",new IntegerSchema().example(5));
                        retry.addRequiredItem("retry_seconds");
                        var schema=new ComposedSchema();
                        schema.addOneOfItem(frame);
                        schema.addOneOfItem(retry);
                        op.getResponses().get("200").setContent(new io.swagger.v3.oas.models.media.Content()
                            .addMediaType("text/event-stream",new io.swagger.v3.oas.models.media.MediaType().schema(schema)));
                        op.setDescription("Use the customer token. Swagger may buffer events until the stream closes. "
                            + "Keep this tab open during delivery or use the README streaming client for live updates. "
                            + "SSE snapshot followed by sampled changes (order_status, rider_assigned, rider_location, eta_updated, snapshot) and delivery_completed. At capacity retry_later replaces the initial snapshot. Reconnect after closure. Schema describes the JSON data of each event.");
                    }
                    for(int code:new int[]{400,401,403,404,405,409,413,415,429,500,503}) {
                        if((code==401 || code==403) && op.getSecurity()!=null && op.getSecurity().isEmpty()
                                && !path.startsWith("/api/auth/")) continue;
                        var response=new io.swagger.v3.oas.models.responses.ApiResponse()
                            .description(org.springframework.http.HttpStatus.valueOf(code).getReasonPhrase())
                            .content(new io.swagger.v3.oas.models.media.Content().addMediaType("application/json",
                                new io.swagger.v3.oas.models.media.MediaType().schema(
                                    new io.swagger.v3.oas.models.media.Schema<>().$ref("#/components/schemas/ErrorBody"))));
                        if(code==429 || code==503) response.addHeaderObject("Retry-After",
                            new io.swagger.v3.oas.models.headers.Header().description("Seconds before retrying a safe or idempotent operation")
                                .schema(new io.swagger.v3.oas.models.media.IntegerSchema()));
                        op.getResponses().putIfAbsent(Integer.toString(code),response);
                    }
                }
            });
        };
    }
}
