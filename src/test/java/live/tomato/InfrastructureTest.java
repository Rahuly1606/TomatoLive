package live.tomato;
import java.util.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;

@org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate
@Testcontainers
@org.junit.jupiter.api.parallel.Isolated
@org.junit.jupiter.api.parallel.Execution(org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD)
@org.springframework.test.context.ActiveProfiles("test")
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
// Outages and deliberate quota exhaustion use a separate database, broker and cache.
class InfrastructureTest {
    @Container static PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>(TestServices.POSTGRES);
    @Container static GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static RabbitMQContainer rabbit=new RabbitMQContainer(TestServices.RABBIT);
    static final String secret=TestServices.secret();
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        TestServices.configure(p,postgres,redis,rabbit,secret);
    }
    @Autowired TestRestTemplate http;
    @org.springframework.test.context.bean.override.mockito.MockitoBean(name="supportHttpClient",enforceOverride=true)
    java.net.http.HttpClient provider;

    @org.junit.jupiter.api.AfterEach void noProviderRequests() {
        org.mockito.Mockito.verifyNoInteractions(provider);
    }

    @Autowired live.tomato.rider.Locations locations;
    @Autowired live.tomato.dispatch.DispatchService dispatch;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient db;

    @Test void brokerOutagePreservesDispatchUntilRecovery(
            @Autowired io.micrometer.core.instrument.MeterRegistry meters,
            @Autowired live.tomato.dispatch.DispatchMetrics metrics) throws Exception {
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Shop',25,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        UUID rider=fixtureRider(true,25.001);
        UUID overdue=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("insert into payments(order_id,status) values(?,'SUCCEEDED')").param(overdue).update();
        try {
            assertThat(rabbit.execInContainer("rabbitmqctl","stop_app").getExitCode()).isZero();
            db.sql("insert into outbox(order_id) values(?)").param(order).update();
            db.sql("insert into outbox(order_id,claim_id,due) values(?,gen_random_uuid(),now()+interval '30 seconds')")
                .param(overdue).update();
            db.sql("update orders set updated_at=now()-interval '16 minutes' where id=?").param(overdue).update();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(15)).until(()->
                db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(overdue).query(Integer.class).single()==1);
            dispatch.expireDispatchWindows();
            assertThat(db.sql("select count(*) from outbox where order_id=?").param(overdue).query(Integer.class).single()).isZero();
            metrics.sampleBroker();
            assertThat(meters.get("tomato.dispatch.broker.sample.up").gauge().value()).isZero();
            assertThat(meters.get("tomato.dispatch.queue.depth").gauge().value()).isEqualTo(-1);
            metrics.sampleDatabase();
            assertThat(meters.get("tomato.dispatch.oldest.ready.seconds").gauge().value()).isLessThan(900);
            assertThat(meters.get("tomato.dispatch.oldest.incident.seconds").gauge().value()).isGreaterThanOrEqualTo(0);
            assertThat(meters.get("tomato.outbox.depth").gauge().value()).isGreaterThanOrEqualTo(1);
            assertThat(meters.get("tomato.dispatch.database.sample.up").gauge().value()).isEqualTo(1);
            org.awaitility.Awaitility.await().during(java.time.Duration.ofSeconds(1)).atMost(java.time.Duration.ofSeconds(5))
                .until(()->db.sql("select count(*) from outbox where order_id=?").param(order).query(Long.class).single()==1);
        } finally {
            assertThat(rabbit.execInContainer("rabbitmqctl","start_app").getExitCode()).isZero();
        }
        locations.update(rider,new live.tomato.rider.Locations.Ping(25.001,40.0,java.time.Instant.now()));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(45)).until(()->!dispatch.pending(rider).isEmpty());
        dispatch.search(overdue);
        assertThat(db.sql("select count(*) from notifications where order_id=? and kind='DISPATCH_FAILURE'")
            .param(overdue).query(Integer.class).single()).isOne();
        dispatch.search(order);
        assertThat(dispatch.pending(rider)).hasSize(1);
    }

    @Test void exhaustedDeliveriesReachDurableParkingWithGeneration(
            @Autowired org.springframework.amqp.rabbit.core.RabbitTemplate broker,
            @Autowired io.micrometer.core.instrument.MeterRegistry meters) {
        String invalid="invalid-"+UUID.randomUUID();
        broker.convertAndSend("","dispatch",invalid,message->{
            message.getMessageProperties().setHeader("dispatch-generation",42L);
            return message;
        });
        var incident=broker.receive("dispatch.parked",45000);
        assertThat(incident).isNotNull();
        assertThat(new String(incident.getBody(),java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(invalid);
        assertThat(incident.getMessageProperties().getHeaders()).containsEntry("dispatch-generation",42L);
        assertThat(meters.get("tomato.dispatch.rejections").counter().count()).isPositive();
        assertThat(meters.get("tomato.dispatch.archive.errors").counter().count()).isPositive();
    }

    @Test void globalQuotaSurvivesChangingForwardedAddresses(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        cache.opsForValue().set("quota:eval","12",Duration.ofSeconds(60));
        try {
            for(String address:java.util.List.of("192.0.2.1","192.0.2.2")) {
                var headers=new HttpHeaders();
                headers.set("X-Forwarded-For",address);
                assertRetry(http.postForEntity("/api/eval/actors",new HttpEntity<>(Map.of(),headers),
                    tools.jackson.databind.JsonNode.class),HttpStatus.TOO_MANY_REQUESTS,"60","/api/eval/actors");
            }
        } finally { cache.delete("quota:eval"); }
    }

    @Test void rateLimitUsesApiErrorShape(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        http.postForEntity("/api/auth/login",Map.of(),String.class);
        String key=peerKey(cache,"auth");
        cache.opsForValue().set(key,"60",java.time.Duration.ofSeconds(60));
        try {
            var response=http.postForEntity("/api/auth/login",Map.of(),tools.jackson.databind.JsonNode.class);
            assertRetry(response,HttpStatus.TOO_MANY_REQUESTS,"60","/api/auth/login");
        } finally {
            cache.delete(key);
        }
    }

    @Test void redisTimeoutReturnsRetryableResponseAndRecovers() throws Exception {
        // Warm the servlet and connection before timing the injected outage.
        assertThat(http.getForEntity("/api/me",String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        try {
            assertThat(redis.execInContainer("redis-cli","CLIENT","PAUSE","30000","ALL").getStdout().strip()).isEqualTo("OK");
            assertRetry(http.getForEntity("/api/me",tools.jackson.databind.JsonNode.class),
                HttpStatus.SERVICE_UNAVAILABLE,"3","/api/me");
        } finally {
            assertThat(redis.execInContainer("redis-cli","CLIENT","UNPAUSE").getStdout().strip()).isEqualTo("OK");
        }
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15))
            .until(()->http.getForEntity("/api/me",String.class).getStatusCode()==HttpStatus.UNAUTHORIZED);
    }

    @Test void postgresConnectionLossAndBackupRestore() throws Exception {
        UUID id=fixtureAccount("CUSTOMER");
        var dump=postgres.execInContainer("pg_dump","-U",postgres.getUsername(),"-Fc","-f","/tmp/fixture.dump",postgres.getDatabaseName());
        assertThat(dump.getExitCode()).isZero();
        assertThat(postgres.execInContainer("createdb","-U",postgres.getUsername(),"restored").getExitCode()).isZero();
        var restore=postgres.execInContainer("pg_restore","--exit-on-error","-U",postgres.getUsername(),"-d","restored","/tmp/fixture.dump");
        assertThat(restore.getExitCode()).isZero();
        var count=postgres.execInContainer("psql","-U",postgres.getUsername(),"-d","restored","-Atc",
            "select count(*) from accounts where id='"+id+"'");
        assertThat(count.getStdout().trim()).isEqualTo("1");
        var disconnect=postgres.execInContainer("psql","-U",postgres.getUsername(),"-d",postgres.getDatabaseName(),"-Atc",
            "select pg_terminate_backend(pid) from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid() and backend_type='client backend'");
        assertThat(disconnect.getStdout()).contains("t");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(30)).ignoreExceptions()
            .until(()->db.sql("select count(*) from accounts where id=?").param(id).query(Long.class).single()==1);
    }

    @Test void webhookQuotaIsIndependentOfGeneralTraffic(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        http.postForEntity("/api/payments/webhook",Map.of(),String.class);
        String key=peerKey(cache,"webhook");
        cache.opsForValue().set(key,"1200",Duration.ofSeconds(60));
        try {
            var response=http.postForEntity("/api/payments/webhook",Map.of(),tools.jackson.databind.JsonNode.class);
            assertRetry(response,HttpStatus.TOO_MANY_REQUESTS,"60","/api/payments/webhook");
            assertThat(http.getForEntity("/api/me",String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        } finally { cache.delete(key); }
    }

    private void assertRetry(ResponseEntity<tools.jackson.databind.JsonNode> response,HttpStatus status,String seconds,String path) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo(seconds);
        assertThat(response.getHeaders().getFirst("X-Request-ID")).isNotBlank();
        var body=response.getBody();
        assertThat(body.path("timestamp").asText()).isNotBlank();
        assertThat(body.path("status").asInt()).isEqualTo(status.value());
        assertThat(body.path("error").asText()).isEqualTo(status.name());
        assertThat(body.path("message").asText()).isNotBlank();
        assertThat(body.path("path").asText()).isEqualTo(path);
    }

    UUID fixtureAccount(String role) {
        UUID id=UUID.randomUUID();
        db.sql("insert into accounts(id,email,name,password_hash,role) values(?,?,'Fixture','disabled-login',?)").params(id,id+"@example.test",role).update();
        return id;
    }

    UUID fixtureRider(boolean available,double lat) {
        UUID rider=fixtureAccount("RIDER");
        db.sql("insert into riders(id,available,capacity) values(?,?,1)").params(rider,available).update();
        locations.update(rider,new live.tomato.rider.Locations.Ping(lat,40.0,java.time.Instant.now()));
        return rider;
    }

    UUID fixtureReady(UUID shop,UUID customer) {
        UUID order=UUID.randomUUID();
        db.sql("""
            insert into orders(id,restaurant_id,customer_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
            select ?,id,?,'Test',latitude,longitude,latitude,longitude,100,5,0,105,'READY' from restaurants where id=?
            """).params(order,customer,shop).update();
        return order;
    }

    private String peerKey(org.springframework.data.redis.core.StringRedisTemplate cache,String group) {
        // Only this disposable instance serves the probe. Match the actual IPv4 or IPv6 peer.
        var keys=cache.keys("limit:"+group+":*");
        assertThat(keys).hasSize(1);
        return keys.iterator().next();
    }
}
