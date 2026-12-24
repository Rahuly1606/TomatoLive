package live.tomato.config;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.security.*;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.simple.JdbcClient;

@Configuration
class ApiConfiguration implements org.springframework.web.servlet.config.annotation.WebMvcConfigurer {
    final JdbcClient db;
    ApiConfiguration(JdbcClient db) { this.db=db; }
    @Override public void addViewControllers(org.springframework.web.servlet.config.annotation.ViewControllerRegistry registry) {
        registry.addRedirectViewController("/", "/docs");
    }
    @Bean java.net.http.HttpClient supportHttpClient() {
        return java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build();
    }
    @Bean OpenAPI api() {
        return new OpenAPI().components(new Components().addSecuritySchemes("bearer",new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
            .addSecurityItem(new SecurityRequirement().addList("bearer"));
    }
    @Scheduled(fixedDelay=3600000) public void cleanSessions() { db.sql("delete from sessions where expires_at<now()").update(); }
    @Bean org.springdoc.core.customizers.OpenApiCustomizer contracts() {
        return spec -> {
            var components=spec.getComponents();
            components.addSecuritySchemes("webhookSignature",new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                .in(SecurityScheme.In.HEADER).name("X-Signature"));
            io.swagger.v3.core.converter.ModelConverters.getInstance()
                .read(live.tomato.common.Errors.ErrorBody.class).forEach(components::addSchemas);
            spec.getPaths().forEach((path,item)->{
                if(!path.startsWith("/api/")) return;
                for(var op:item.readOperations()) {
                    if(java.util.Set.of("/api/auth/register","/api/auth/login","/api/auth/refresh","/api/eval/actors").contains(path))
                        op.setSecurity(java.util.List.of());
                    if(path.equals("/api/payments/webhook"))
                        op.setSecurity(java.util.List.of(new SecurityRequirement().addList("webhookSignature")));
                    if(path.endsWith("/track"))
                        op.setDescription("SSE snapshot followed by sampled changes (order_status, rider_assigned, rider_location, eta_updated, snapshot) and delivery_completed. At capacity retry_later replaces the initial snapshot. Reconnect after closure.");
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
