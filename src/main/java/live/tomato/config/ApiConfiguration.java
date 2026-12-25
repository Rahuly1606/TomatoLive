package live.tomato.config;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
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
            Schema<?> registrationSchema=components.getSchemas().get("Registration");
            var registration=registrationSchema.getProperties();
            var publicRole=new StringSchema();
            publicRole.setEnum(List.of("CUSTOMER","RESTAURANT","RIDER"));
            registration.put("role",publicRole);
            registration.get("password").setDescription("12–72 characters, up to 72 UTF-8 bytes. Use a unique test password.");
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
                            + "Paste only its token in Authorize â†’ bearer. Use the restaurant id and item_id from this batch.");
                        op.getRequestBody().getContent().get("application/json").setExample(java.util.Map.of(
                            "riders",1,"restaurants",1,"customers",1,"rider_capacity",2,
                            "near",java.util.Map.of("lat",16.5062,"lng",80.648)));
                    }
                    if(path.equals("/api/payments/webhook")) {
                        op.setSecurity(java.util.List.of(new SecurityRequirement().addList("webhookSignature")));
                        op.getRequestBody().getContent().get("application/json").setSchema(paymentEvent());
                        op.setDescription("Use a unique event id (1–150 characters), type payment.succeeded or payment.failed, "
                            + "data.order_id (UUID) and data.amount (integer order total in paise). "
                            + "Sign the Unix timestamp, a dot and the exact JSON bytes with HMAC-SHA256. "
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
                    describeInputs(path,item,op);
                    for(int code:new int[]{400,401,403,404,405,409,413,415,429,500,503}) {
                        if((code==401 || code==403) && op.getSecurity()!=null && op.getSecurity().isEmpty()
                                && !path.startsWith("/api/auth/")) continue;
                        var response=new io.swagger.v3.oas.models.responses.ApiResponse()
                            .description(org.springframework.http.HttpStatus.valueOf(code).getReasonPhrase())
                            .content(new io.swagger.v3.oas.models.media.Content().addMediaType("application/json",
                                new io.swagger.v3.oas.models.media.MediaType().schema(
                                    new io.swagger.v3.oas.models.media.Schema<>().$ref("#/components/schemas/ErrorBody"))));
                        if(code==400 && path.equals("/api/auth/register"))
                            response.getContent().get("application/json").setExample(java.util.Map.of(
                                "timestamp","2026-12-25T12:00:00Z","status",400,"error","BAD_REQUEST",
                                "message","password must contain between 12 and 72 characters","path",path));
                        if(code==429 || code==503) response.addHeaderObject("Retry-After",
                            new io.swagger.v3.oas.models.headers.Header().description("Seconds before retrying a safe or idempotent operation")
                                .schema(new io.swagger.v3.oas.models.media.IntegerSchema()));
                        op.getResponses().putIfAbsent(Integer.toString(code),response);
                    }
                }
            });
        };
    }
    private static final String PLACE="Supply a nonblank address (up to 500 characters), latitude from -85 to 85 and longitude from -180 to 180.";
    private static final String RIDER="Use the rider token and the matching rider UUID. ";
    private static final String ADMIN="Requires an administrator token. Evaluation actors receive 403. See the README for local admin setup. ";

    private static void describeInputs(String path,io.swagger.v3.oas.models.PathItem item,Operation op) {
        boolean post=op==item.getPost(),get=op==item.getGet();
        String description=switch(path) {
            case "/api/auth/register" -> "Use a valid email (up to 254 characters) and a nonblank name (up to 100 characters). "
                + "**Password must contain 12–72 characters and fit within 72 UTF-8 bytes.** "
                + "Choose CUSTOMER, RESTAURANT or RIDER. Public registration cannot create an ADMIN.";
            case "/api/auth/login" -> "Use your registered email (up to 254 characters) and nonblank password (up to 72 characters and 72 UTF-8 bytes). Evaluation actors use their issued tokens instead.";
            case "/api/auth/refresh" -> "Supply the latest nonblank refresh_token (up to 100 characters). Store both replacement tokens. A used refresh token cannot be reused.";
            case "/api/auth/logout" -> "Authorize with the access token for the session to end. No request body is needed.";
            case "/api/me" -> get?"Authorize with your access token to view your own profile."
                :"Supply a nonblank name (up to 100 characters). Optional phone may be empty or 6–24 characters using digits, spaces, +, - and parentheses.";
            case "/api/me/addresses" -> post?"Customer token required. "+PLACE:"List your saved addresses.";
            case "/api/me/addresses/{id}" -> op==item.getPut()?"Use your saved address UUID. "+PLACE:"Use your saved address UUID to delete it.";
            case "/api/restaurants" -> "List available restaurants visible to your account. Evaluation actors share a catalog only within their batch.";
            case "/api/restaurants/{id}/menu" -> "Use a restaurant UUID from the catalog. Copy a returned item UUID for checkout.";
            case "/api/restaurants/me" -> "Restaurant token required. Set available to true to accept orders. In place, supply the pickup location. "+PLACE;
            case "/api/restaurants/me/menu" -> "Restaurant token required. Configure the restaurant first. Supply a nonblank name (up to 100 characters) and integer price in paise from 1 to 10000000.";
            case "/api/orders" -> post?"Customer token required. Replace restaurant_id and item_id with real UUIDs from the same menu. "
                + "Supply 1–100 distinct items with integer quantity 1–100 each. For destination, use the following limits. "+PLACE
                + " Use a new Idempotency-Key per order and reuse it for identical retries. Save the returned id and total for payment."
                :"List orders visible to your role. Filter by status or ACTIVE. For cursor pagination pass after with page 0.";
            case "/api/orders/{id}" -> "Use an order UUID visible to your account. Check payment_status separately from status.";
            case "/api/orders/{id}/status" -> "Use the order UUID and an uppercase status. After payment the restaurant sets ACCEPTED then READY. "
                + "The assigned rider sets PICKED_UP then DELIVERED. The customer or restaurant can set CANCELLED only from PLACED with a nonblank reason. Any reason is limited to 500 characters.";
            case "/api/riders/{id}/location" -> RIDER+(post?"Supply latitude from -85 to 85, longitude from -180 to 180 and a fresh ISO 8601 timestamp in UTC. "
                + "Send a new location every five seconds. A rider goes offline after 60 seconds without a fresh ping.":"Read the latest fresh location.");
            case "/api/riders/{id}/availability" -> RIDER+(get?"Read current capacity and online status.":"Supply integer capacity 1–10 and optional available (true or false). Send fresh GPS separately.");
            case "/api/riders/{id}/offers" -> RIDER+"List pending offers. Copy offer_id for acceptance or rejection.";
            case "/api/riders/{id}/offers/{offerId}/accept","/api/riders/{id}/offers/{offerId}/reject" ->
                RIDER+"Use the pending offer UUID within 30 seconds. No request body is needed.";
            case "/api/riders/{id}/route" -> RIDER+"Lists active batched stops in delivery order. A single unbatched assignment returns an empty list.";
            case "/api/support/ask" -> "Use the customer token, your order_id UUID and a nonblank question of up to 1000 characters. Try: `Where is my order?`";
            case "/api/notifications" -> "List notifications for the authorized account.";
            case "/api/notifications/{id}/read" -> "Use the integer notification ID from your notifications. No request body is needed.";
            case "/api/eval/actors" -> "Start here for an isolated demo. Use integer counts for riders and customers (0–100 each), restaurants (0–20) and rider_capacity (1–10). "
                + "Supply near with lat from -84 to 84 and lng from -179 to 179. Use separate Swagger tabs and paste each token alone into Authorize → bearer.";
            case "/api/eval/report" -> "Use a customer token and an orders array of 1–1000 order UUIDs from the same evaluation batch.";
            case "/api/admin/users/{id}/enabled" -> ADMIN+"Supply a user UUID and enabled (true or false).";
            case "/api/admin/stats" -> ADMIN+"No parameters or body required.";
            case "/api/admin/{resource}" -> ADMIN+"Choose users, customers, restaurants, riders, orders, offers, pending-offers, expired-offers, active-deliveries, completed-deliveries, payment-reviews, payments, attempts, failed-jobs, deliveries or audit.";
            case "/api/admin/orders/{id}/delay" -> ADMIN+"Supply the order UUID for delay classification.";
            case "/api/admin/orders/{id}/close" -> ADMIN+"Supply the order UUID, current expected_status, responsible_id (assigned rider UUID or restaurant UUID if unassigned) and a nonblank reason up to 500 characters.";
            case "/api/admin/failed-jobs/{failureId}/retry" -> ADMIN+"Use the integer failure ID from failed-jobs for an unresolved READY order.";
            default -> op.getDescription();
        };
        op.setDescription(description);
        if(op.getParameters()==null) return;
        for(var p:op.getParameters()) {
            String hint=switch(p.getName()) {
                case "Idempotency-Key" -> "Required. Use 1–128 ASCII letters, digits, periods, underscores, colons or hyphens.";
                case "X-Signature" -> "Required. Paste the complete signed header value for the exact request body.";
                case "page" -> "Zero-based integer page. Defaults to 0.";
                case "before" -> "Positive integer cursor for attempts, failed-jobs or audit only. Leave page at 0.";
                case "after" -> "Order UUID from the previous page. Leave page at 0.";
                case "status" -> "Optional filter. Use ACTIVE, PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED or CANCELLED.";
                case "waitForOffer" -> "Set true to wait briefly for an offer. Defaults to false.";
                case "failureId" -> "Integer failure ID.";
                case "offerId" -> "Offer UUID from the rider’s pending offers.";
                case "id" -> path.startsWith("/api/notifications/")?"Integer notification ID.":"UUID of the resource in the path.";
                case "resource" -> "Choose one of the resource names listed above.";
                default -> p.getDescription();
            };
            p.setDescription(hint);
        }
    }
}
