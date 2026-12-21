package live.tomato.payment;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class WebhookServiceTest {
    final String secret=java.util.UUID.randomUUID().toString();
    final WebhookService service=new WebhookService(secret,300,null,null);
    final Instant now=Instant.now();
    final byte[] body="{ \"id\": \"event\" }".getBytes();
    String sign(long ts) throws Exception {
        var mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(),"HmacSHA256"));
        mac.update((ts+".").getBytes());
        return "t="+ts+",v1="+HexFormat.of().formatHex(mac.doFinal(body));
    }
    @Test void acceptsOriginalBytesOnly() throws Exception {
        String signature=sign(now.getEpochSecond());
        service.verify(signature,body,now);
        assertThatThrownBy(()->service.verify(signature,"{}".getBytes(),now)).hasMessageContaining("401");
    }
    @Test void rejectsStaleFutureAndMalformedHeaders() throws Exception {
        for(String signature:new String[]{sign(now.getEpochSecond()-301),sign(now.getEpochSecond()+301),"t=NaN,v1=abc"})
            assertThatThrownBy(()->service.verify(signature,body,now)).hasMessageContaining("401");
    }
}
