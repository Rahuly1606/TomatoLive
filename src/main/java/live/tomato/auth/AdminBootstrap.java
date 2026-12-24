package live.tomato.auth;
import java.util.Locale;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@Configuration
@ConditionalOnProperty(name="tomato.bootstrap-admin",havingValue="true")
class AdminBootstrap {
    @Bean ApplicationRunner bootstrapAdmin(Accounts accounts,BCryptPasswordEncoder passwords,jakarta.validation.Validator validator,
        @Value("${ADMIN_EMAIL}") String email,
        @Value("${ADMIN_PASSWORD}") String password) {
        return args->{
            if(!validator.validate(new AuthController.Login(email,password)).isEmpty()
                    || password.length()<16 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
                throw new IllegalArgumentException("Invalid administrative bootstrap credentials");
            String normalized=email.toLowerCase(Locale.ROOT);
            var existing=accounts.findByEmail(normalized);
            if(existing.isPresent()) {
                if(existing.get().role!=Account.Role.ADMIN) throw new IllegalStateException("Bootstrap email already registered");
                if(!existing.get().enabled) throw new IllegalStateException("Bootstrap administrator is disabled");
                return;
            }
            accounts.saveAndFlush(new Account(normalized,"Administrator",passwords.encode(password),Account.Role.ADMIN));
        };
    }
}
