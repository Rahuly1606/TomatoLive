package live.tomato.payment;
import java.nio.charset.StandardCharsets;
import java.security.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class WebhookService {
    private static final Pattern SIGNATURE=Pattern.compile("t=([0-9]{1,12}),v1=([a-fA-F0-9]{64})");
    private final byte[] secret;
    private final long tolerance;
    private final JdbcClient db;
    private final ObjectMapper json;
    WebhookService(@Value("${tomato.webhook-secret}") String secret,@Value("${WEBHOOK_TOLERANCE_SECONDS:300}") long tolerance,JdbcClient db,ObjectMapper json) {
        if(secret.isBlank()) throw new IllegalArgumentException("Webhook secret is required");
        this.secret=secret.getBytes(StandardCharsets.UTF_8);
        this.tolerance=tolerance; this.db=db; this.json=json;
    }
    void verify(String signature,byte[] bytes,Instant now) {
        var parts=SIGNATURE.matcher(signature);
        if(!parts.matches() || Math.abs(now.getEpochSecond()-Long.parseLong(parts.group(1)))>tolerance)
            throw new ResponseStatusException(UNAUTHORIZED,"Invalid webhook signature or timestamp");
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret,"HmacSHA256"));
            mac.update((parts.group(1)+".").getBytes(StandardCharsets.US_ASCII));
            if(!MessageDigest.isEqual(mac.doFinal(bytes),HexFormat.of().parseHex(parts.group(2))))
                throw new ResponseStatusException(UNAUTHORIZED,"Invalid webhook signature");
        } catch(GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    @Transactional
    public void receive(String signature,byte[] bytes) {
        verify(signature,bytes,Instant.now());
        JsonNode event;
        UUID order;
        try {
            event=json.readTree(bytes);
            order=UUID.fromString(event.path("data").path("order_id").asText());
        } catch(Exception e) { throw new ResponseStatusException(BAD_REQUEST,"Provide a JSON payment event with a valid data.order_id UUID"); }
        String id=event.path("id").asText(""),type=event.path("type").asText("");
        var amount=event.path("data").path("amount");
        if(id.isBlank() || id.length()>150)
            throw new ResponseStatusException(BAD_REQUEST,"id must be a nonblank event ID of at most 150 characters");
        if(!amount.isIntegralNumber() || !amount.canConvertToLong())
            throw new ResponseStatusException(BAD_REQUEST,"data.amount must be a 64-bit integer in paise");
        if(!Set.of("payment.succeeded","payment.failed").contains(type))
            throw new ResponseStatusException(BAD_REQUEST,"type must be payment.succeeded or payment.failed");
        long total=db.sql("select total from orders where id=? for update").param(order).query(Long.class).optional()
            .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
        if(total!=amount.longValue()) throw new ResponseStatusException(CONFLICT,"Payment amount mismatch");
        boolean inserted=db.sql("""
            with received as (
                insert into webhook_events(id,order_id,payload) values(?,?,replay_fingerprint(?::jsonb))
                on conflict do nothing returning id,order_id
            ), applied as (
                update payments p set status=?,event_id=r.id from received r
                where p.order_id=r.order_id and p.status<>'SUCCEEDED'
            )
            select exists(select 1 from received)
            """).params(id,order,event.toString(),type.equals("payment.succeeded")?"SUCCEEDED":"FAILED")
            .query(Boolean.class).single();
        if(!inserted) {
            if(!db.sql("select payload in (?::jsonb,replay_fingerprint(?::jsonb)) from webhook_events where id=?")
                    .params(event.toString(),event.toString(),id).query(Boolean.class).single())
                throw new ResponseStatusException(CONFLICT,"Event identifier reused");
            return;
        }
        live.tomato.common.Committed.run(()->org.slf4j.LoggerFactory.getLogger(getClass()).atInfo().addKeyValue("order_id",order).addKeyValue("type",type).log("Payment webhook processed"));
    }
}
