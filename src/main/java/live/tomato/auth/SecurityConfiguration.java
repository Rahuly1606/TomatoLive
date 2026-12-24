package live.tomato.auth;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import jakarta.servlet.DispatcherType;

@Configuration
class SecurityConfiguration {
    @Bean BCryptPasswordEncoder passwords() { return new BCryptPasswordEncoder(12); }
    @Bean SecretKey key(@Value("${tomato.jwt-secret}") String encoded) {
        byte[] key = Base64.getDecoder().decode(encoded);
        if (key.length < 32) throw new IllegalArgumentException("JWT_SECRET requires 32 random bytes or more");
        return new SecretKeySpec(key,"HmacSHA256");
    }
    @Bean JwtEncoder encoder(SecretKey key) { return new NimbusJwtEncoder(new ImmutableSecret<>(key)); }
    @Bean JwtDecoder decoder(SecretKey key, JdbcClient db,org.springframework.core.env.Environment env) {
        boolean evaluation=env.getProperty("tomato.eval-enabled",Boolean.class,false) && !env.matchesProfiles("production");
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key).build();
        OAuth2TokenValidator<Jwt> active = jwt -> {
            UUID session,subject;
            try {
                session=UUID.fromString(Objects.requireNonNull(jwt.getClaimAsString("sid")));
                subject=UUID.fromString(Objects.requireNonNull(jwt.getSubject()));
            } catch(IllegalArgumentException | NullPointerException invalid) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
            }
            boolean valid = db.sql("""
                select exists(select 1 from sessions s join accounts a on a.id=s.account_id
                 where s.id=? and a.id=? and a.enabled and s.expires_at>now() and a.role=?
                   and (a.evaluation_run is null or (? and a.created_at+interval '48 hours'>now())))
                """).params(session,subject,Objects.toString(jwt.getClaimAsString("scope"),""),evaluation)
                .query(Boolean.class).single();
            return valid ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer("tomato-live"),active));
        return decoder;
    }
    @Bean SecurityFilterChain security(HttpSecurity http,tools.jackson.databind.ObjectMapper json) throws Exception {
        org.springframework.security.web.AuthenticationEntryPoint unauthorized=(req,res,error)->{
            res.setHeader("WWW-Authenticate","Bearer");
            writeError(json,req,res,401,"UNAUTHORIZED","Valid bearer token required");
        };
        org.springframework.security.web.access.AccessDeniedHandler forbidden=(req,res,error)->writeError(json,req,res,403,"FORBIDDEN","Access denied");
        return http.csrf(c -> c.disable()).cors(org.springframework.security.config.Customizer.withDefaults()).sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a.dispatcherTypeMatchers(DispatcherType.ERROR,DispatcherType.ASYNC).permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET,"/").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.HEAD,"/").permitAll()
                .requestMatchers("/docs","/swagger-ui/**","/v3/api-docs/**","/actuator/health/**").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/auth/register","/api/auth/login","/api/auth/refresh","/api/payments/webhook","/api/eval/actors").permitAll()
                .requestMatchers("/api/admin/**","/actuator/metrics/**").hasAuthority("SCOPE_ADMIN").anyRequest().authenticated())
            .exceptionHandling(e->e.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
            .oauth2ResourceServer(r -> r.jwt(j -> {}).authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden)).build();
    }
    private static void writeError(tools.jackson.databind.ObjectMapper json,jakarta.servlet.http.HttpServletRequest req,
        jakarta.servlet.http.HttpServletResponse res,int status,String code,String message) throws java.io.IOException {
        res.setStatus(status);res.setContentType("application/json");
        json.writeValue(res.getOutputStream(),Map.of("timestamp",java.time.Instant.now(),"status",status,"error",code,"message",message,"path",req.getRequestURI()));
    }
    @Bean org.springframework.web.cors.CorsConfigurationSource cors(@Value("${CORS_ORIGINS:}") String origins) {
        var settings=new org.springframework.web.cors.CorsConfiguration();
        settings.setAllowedOrigins(Arrays.stream(origins.split(",")).map(String::trim).filter(s->!s.isEmpty()).toList());
        settings.setAllowedMethods(List.of("GET","POST","PUT","PATCH","DELETE","OPTIONS"));
        settings.setAllowedHeaders(List.of("Authorization","Content-Type","Idempotency-Key","Last-Event-ID"));
        settings.setExposedHeaders(List.of("X-Request-ID","Retry-After"));
        var source=new org.springframework.web.cors.UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**",settings);
        return source;
    }
}
