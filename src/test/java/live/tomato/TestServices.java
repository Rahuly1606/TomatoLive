package live.tomato;

import java.util.Base64;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.*;

final class TestServices {
    private TestServices() {}

    // Select only known disposable stacks. Never accept a database URL from the host.
    private static final boolean PARITY=Boolean.getBoolean("tomato.test.parity");
    static final String POSTGRES=PARITY?"postgres:17-alpine":"postgres:16-alpine";
    static final String RABBIT=PARITY?"rabbitmq:4-management-alpine":"rabbitmq:3.13-management-alpine";


    static String secret() {
        byte[] bytes=new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    static String redisUrl(GenericContainer<?> redis) {
        String host=redis.getHost();
        if(host.contains(":") && !host.startsWith("[")) host="["+host+"]";
        return "redis://"+host+":"+redis.getMappedPort(6379);
    }

    static void configure(DynamicPropertyRegistry p,PostgreSQLContainer<?> postgres,
            GenericContainer<?> redis,RabbitMQContainer rabbit,String secret) {
        p.add("spring.datasource.url",postgres::getJdbcUrl);
        p.add("spring.datasource.username",postgres::getUsername);
        p.add("spring.datasource.password",postgres::getPassword);
        p.add("spring.rabbitmq.addresses",rabbit::getAmqpUrl);
        p.add("spring.data.redis.url",()->redisUrl(redis));
        p.add("tomato.jwt-secret",()->secret);
        p.add("tomato.webhook-secret",()->secret);
        p.add("OPENAI_API_KEY",()->"");
        p.add("GROQ_API_KEY",()->"");
        p.add("DISPATCH_RADIUS_KM",()->"15");
        p.add("DISPATCH_MAX_WAIT_SECONDS",()->"900");
        p.add("DB_POOL_SIZE",()->"20");
        p.add("DISPATCH_WORKERS",()->"4");
        p.add("OUTBOX_INTERVAL_MS",()->"250");
        p.add("tomato.eval-enabled",()->"true");
        p.add("tomato.bootstrap-admin",()->"false");
    }
}
