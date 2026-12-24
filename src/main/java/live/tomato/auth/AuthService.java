package live.tomato.auth;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class AuthService {
    private final Accounts accounts;
    private final JdbcClient db;
    private final BCryptPasswordEncoder passwords;
    private final JwtEncoder encoder;
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;
    private final boolean evaluation;
    AuthService(Accounts accounts, JdbcClient db, BCryptPasswordEncoder passwords, JwtEncoder encoder,
                org.springframework.core.env.Environment env) {
        this.evaluation=env.getProperty("tomato.eval-enabled",Boolean.class,false) && !env.matchesProfiles("production");
        this.accounts=accounts;
        this.db=db;
        this.passwords=passwords;
        this.encoder=encoder;
        this.dummyHash=passwords.encode(UUID.randomUUID().toString());
    }
    public record Tokens(UUID id,String role,String token,String refresh_token) {}
    @Transactional
    public Tokens register(String email,String name,String password,Account.Role role) {
        if (role==Account.Role.ADMIN) throw new ResponseStatusException(FORBIDDEN,"Admin registration is restricted");
        if (password.getBytes(StandardCharsets.UTF_8).length>72) throw new ResponseStatusException(BAD_REQUEST,"Password exceeds 72 bytes");
        Account a=accounts.insert(new Account(email.toLowerCase(Locale.ROOT),name.strip(),passwords.encode(password),role));
        return issue(a);
    }
    // Evaluation sessions never have a password. This marker cannot authenticate.
    private static final String SESSION_ONLY="!session-only";
    @Transactional
    public Tokens createEvaluationSession(Account.Role role) {
        return createEvaluationSession(role,UUID.randomUUID());
    }
    @Transactional
    public Tokens createEvaluationSession(Account.Role role,UUID run) {
        if(!evaluation || role==Account.Role.ADMIN) throw new ResponseStatusException(FORBIDDEN);
        Account account=new Account(UUID.randomUUID(),UUID.randomUUID()+"@example.invalid",
            "Evaluation "+role,SESSION_ONLY,role,Objects.requireNonNull(run),true);
        return issue(accounts.insert(account));
    }
    @Transactional
    public Tokens login(String email,String password) {
        if(password.getBytes(StandardCharsets.UTF_8).length>72)
            throw new ResponseStatusException(UNAUTHORIZED,"Invalid credentials");
        Account a=accounts.findByEmail(email.toLowerCase(Locale.ROOT)).orElse(null);
        boolean canLogin=a!=null && !SESSION_ONLY.equals(a.passwordHash());
        // Recheck after BCrypt and hold the account lock through session insertion.
        if (!passwords.matches(password,canLogin?a.passwordHash():dummyHash) || !canLogin || !a.enabled() ||
                db.sql("select id from accounts where id=? and enabled for share")
                    .param(a.id()).query(UUID.class).optional().isEmpty())
            throw new ResponseStatusException(UNAUTHORIZED,"Invalid credentials");
        return issue(a);
    }
    @Transactional
    public Tokens refresh(String token) {
        // Disablement locks the account before deleting sessions. Use the same order
        // here, then consume the token exactly once even with competing refreshes.
        String digest=hash(token);
        UUID account=db.sql("""
            select a.id from accounts a join sessions s on s.account_id=a.id
            where s.refresh_hash=? and a.enabled and s.expires_at>clock_timestamp()
              and (a.evaluation_run is null or (? and a.created_at+interval '48 hours'>clock_timestamp())) for share of a
            """).params(digest,evaluation).query(UUID.class).optional()
            .orElseThrow(()->new ResponseStatusException(UNAUTHORIZED,"Invalid refresh token"));
        if(db.sql("delete from sessions where refresh_hash=? and account_id=? and expires_at>clock_timestamp()")
                .params(digest,account).update()!=1)
            throw new ResponseStatusException(UNAUTHORIZED,"Invalid refresh token");
        return issue(accounts.findById(account).filter(a->a.enabled()).orElseThrow(()->new ResponseStatusException(UNAUTHORIZED,"Inactive account")));
    }
    private Tokens issue(Account a) {
        UUID sid=UUID.randomUUID();
        byte[] bytes=new byte[32];
        random.nextBytes(bytes);
        String refresh=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.sql("""
            insert into sessions(id,account_id,refresh_hash,expires_at)
            select ?,id,?,case when evaluation_run is null then now()+interval '14 days'
                               else created_at+interval '48 hours' end from accounts where id=?
            """).params(sid,hash(refresh),a.id()).update();
        Instant now=Instant.now();
        JwtClaimsSet claims=JwtClaimsSet.builder().issuer("tomato-live").subject(a.id().toString())
            .claim("scope",a.role().name()).claim("sid",sid.toString()).issuedAt(now).expiresAt(now.plusSeconds(900)).build();
        String jwt=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
        return new Tokens(a.id(),a.role().name(),jwt,refresh);
    }
    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public void logout(Jwt jwt) {
        db.sql("delete from sessions where id=?").param(UUID.fromString(jwt.getClaimAsString("sid"))).update();
    }
}
