package live.tomato;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import io.micrometer.core.instrument.MeterRegistry;
import live.tomato.common.Actor;
import live.tomato.dispatch.DispatchService;
import live.tomato.order.OrderService;
import live.tomato.rider.Locations;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@org.junit.jupiter.api.parallel.Isolated
@org.springframework.test.context.ActiveProfiles("test")
@org.springframework.test.annotation.DirtiesContext
@org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "tomato.idle.enabled=true","tomato.idle.check-ms=200","spring.datasource.hikari.minimum-idle=0",
    "spring.datasource.hikari.keepalive-time=0","spring.datasource.hikari.idle-timeout=30000"})
class IdleDispatchTest {
    @Container static PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>(TestServices.POSTGRES);
    @Container static GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static RabbitMQContainer rabbit=new RabbitMQContainer(TestServices.RABBIT);
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        TestServices.configure(p,postgres,redis,rabbit,TestServices.secret());
    }

    @Autowired JdbcClient db;
    @Autowired TestRestTemplate http;
    @Autowired MeterRegistry meters;
    @Autowired OrderService orders;
    @Autowired DispatchService dispatch;
    @Autowired Locations locations;
    @Autowired TransactionTemplate transactions;

    private UUID account(String role) {
        UUID id=UUID.randomUUID();
        db.sql("insert into accounts(id,email,name,password_hash,role) values(?,?,'Fixture','disabled',?)")
            .params(id,id+"@example.test",role).update();
        return id;
    }

    @Test void idleProbesLeavePoolEmptyThenCommittedWorkResumesAndDrains(
            @Autowired com.zaxxer.hikari.HikariDataSource pool) throws Exception {
        UUID shop=account("RESTAURANT"),customer=account("CUSTOMER"),order=UUID.randomUUID();
        db.sql("insert into restaurants values(?,'Shop',25,40,true)").param(shop).update();
        db.sql("""
            insert into orders(id,restaurant_id,customer_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
            values(?,?,?,'Test',25,40,25,40,100,5,0,105,'ACCEPTED')
            """).params(order,shop,customer).update();
        var actor=new Actor(shop,"RESTAURANT");
        var ready=new OrderService.Change("READY",null);
        await().atMost(Duration.ofSeconds(75)).until(()->pool.getHikariPoolMXBean().getTotalConnections()==0);
        var acquisitions=meters.get("hikaricp.connections.acquire").timer();
        long before=acquisitions.count();
        for(int i=0;i<3;i++) {
            assertThat(http.getForObject("/actuator/health/liveness",String.class)).contains("UP");
            Thread.sleep(1000);
        }
        assertThat(acquisitions.count()).isEqualTo(before);
        assertThat(http.getForObject("/actuator/health/readiness",String.class)).contains("UP");
        assertThat(acquisitions.count()).isGreaterThan(before);

        transactions.executeWithoutResult(tx->{
            orders.change(actor,order,ready);
            tx.setRollbackOnly();
        });
        assertThat(db.sql("select count(*) from outbox").query(Integer.class).single()).isZero();
        orders.change(actor,order,ready);
        await().atMost(Duration.ofSeconds(10)).until(()->db.sql("select exists(select 1 from dispatch_attempts where order_id=?)")
            .param(order).query(Boolean.class).single());
        UUID rider=account("RIDER");
        db.sql("insert into riders(id,available,capacity) values(?,true,1)").param(rider).update();
        locations.update(rider,new Locations.Ping(25.001,40.0,Instant.now()));
        await().atMost(Duration.ofSeconds(25)).until(()->!dispatch.pending(rider).isEmpty());
        UUID offer=(UUID)dispatch.pending(rider).getFirst().get("offer_id");
        Thread.sleep(1000);
        db.sql("update offers set expires_at=now()-interval '1 second' where id=?").param(offer).update();
        await().atMost(Duration.ofSeconds(6)).until(()->"EXPIRED".equals(
            db.sql("select status from offers where id=?").param(offer).query(String.class).single()));
    }
}
