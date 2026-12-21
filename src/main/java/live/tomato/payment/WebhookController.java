package live.tomato.payment;
import org.springframework.web.bind.annotation.*;

@RestController
class WebhookController {
    final WebhookService payments;
    WebhookController(WebhookService payments) { this.payments=payments; }
    @PostMapping("/api/payments/webhook") void receive(@RequestHeader("X-Signature") String signature,@RequestBody byte[] bytes) {
        payments.receive(signature,bytes);
    }
}
