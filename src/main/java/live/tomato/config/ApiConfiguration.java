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
    @Override public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
        registry.addInterceptor(new org.springframework.web.servlet.HandlerInterceptor() {
            @Override public void afterCompletion(jakarta.servlet.http.HttpServletRequest request,
                jakarta.servlet.http.HttpServletResponse response,Object handler,Exception error) {
                Object route=request.getAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                org.slf4j.LoggerFactory.getLogger("tomato.http").atInfo().addKeyValue("method",request.getMethod())
                    .addKeyValue("route",route).addKeyValue("status",response.getStatus()).log("HTTP request");
            }
        }).addPathPatterns("/api/**");
    }
}
