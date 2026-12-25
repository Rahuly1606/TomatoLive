package live.tomato.auth;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private final AuthService auth;
    AuthController(AuthService auth) { this.auth=auth; }
    record Registration(@NotBlank @Email @Size(max=254) String email,@NotBlank @Size(max=100) String name,
                        @NotBlank @Size(min=12,max=72,message="must contain between {min} and {max} characters") String password,
                        @NotNull Account.Role role) {}
    record Login(@NotBlank @Email @Size(max=254) String email,@NotBlank @Size(max=72) String password) {}
    record Refresh(@NotBlank @Size(max=100) String refresh_token) {}
    @PostMapping("/register") AuthService.Tokens register(@Valid @RequestBody Registration r) { return auth.register(r.email,r.name,r.password,r.role); }
    @PostMapping("/login") AuthService.Tokens login(@Valid @RequestBody Login r) { return auth.login(r.email,r.password); }
    @PostMapping("/refresh") AuthService.Tokens refresh(@Valid @RequestBody Refresh r) { return auth.refresh(r.refresh_token); }
    @PostMapping("/logout") void logout(@AuthenticationPrincipal Jwt jwt) { auth.logout(jwt); }
}
