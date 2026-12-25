package live.tomato.auth;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/me")
class ProfileController {
    private final JdbcClient db;
    ProfileController(JdbcClient db) { this.db=db; }
    record Profile(UUID id,String email,String name,String role,String phone) {}
    record Edit(@NotBlank @Size(max=100) String name,
                @Pattern(regexp="^(?:[+0-9 ()-]{6,24})?$",message="must be empty or contain 6 to 24 characters using digits, spaces, +, - or parentheses") String phone) {}
    @GetMapping Profile profile(@AuthenticationPrincipal Jwt jwt) {
        return db.sql("select id,email,name,role,phone from accounts where id=?").param(UUID.fromString(jwt.getSubject())).query(Profile.class).single();
    }
    @PatchMapping void edit(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Edit edit) {
        // Keep null and omitted phone values compatible with existing clients.
        db.sql("update accounts set name=?,phone=nullif(coalesce(?,phone),'') where id=?")
            .params(edit.name.strip(),edit.phone,UUID.fromString(jwt.getSubject())).update();
    }
}
