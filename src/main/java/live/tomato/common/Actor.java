package live.tomato.common;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.FORBIDDEN;

public record Actor(UUID id,String role) {
    public static Actor from(Jwt jwt) { return new Actor(UUID.fromString(jwt.getSubject()),jwt.getClaimAsString("scope")); }
    public void require(String expected) {
        if (!role.equals(expected)) throw new ResponseStatusException(FORBIDDEN,"Role cannot perform this operation");
    }
    public void self(UUID target) {
        if (!id.equals(target)) throw new ResponseStatusException(FORBIDDEN,"Access denied");
    }
}
