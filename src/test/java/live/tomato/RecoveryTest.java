package live.tomato;

import java.util.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import live.tomato.auth.*;
import live.tomato.common.Actor;
import live.tomato.dispatch.DispatchService;
import live.tomato.order.OrderService;
import live.tomato.restaurant.CatalogController.Place;
import live.tomato.rider.Locations;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.junit.jupiter.Container;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class RecoveryTest {
    @Container static PostgreSQLContainer<?> pg=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static RabbitMQContainer rabbit=new RabbitMQContainer("rabbitmq:3.13-management-alpine");
    final String secret=Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes());

    private ConfigurableApplicationContext start(String database,int cache) {
        var app=new SpringApplication(TomatoApplication.class);
        app.setAdditionalProfiles("production");
        app.addInitializers(context->context.getEnvironment().getPropertySources().addFirst(
            new MapPropertySource("disposable",Map.ofEntries(
                Map.entry("server.port","0"),Map.entry("server.address","127.0.0.1"),
                Map.entry("spring.datasource.url",database),Map.entry("spring.datasource.username",pg.getUsername()),
                Map.entry("spring.datasource.password",pg.getPassword()),Map.entry("spring.datasource.hikari.maximum-pool-size",10),
                Map.entry("spring.datasource.hikari.connection-init-sql","set lock_timeout='500ms'"),
                Map.entry("spring.data.redis.url","redis://"+redis.getHost()+":"+redis.getMappedPort(6379)+"/"+cache),
                Map.entry("spring.rabbitmq.addresses",rabbit.getAmqpUrl()),Map.entry("tomato.jwt-secret",secret),
                Map.entry("tomato.webhook-secret",secret),Map.entry("tomato.bootstrap-admin",false),
                Map.entry("GROQ_API_KEY",""),Map.entry("OPENAI_API_KEY","")))));
        return app.run();
    }

    @Test void restartOnRestoredDatabaseReconcilesActiveFailedAndPendingWork() throws Exception {
        UUID shop=UUID.randomUUID(),item=UUID.randomUUID(),rider=UUID.randomUUID();
        var cart=new OrderService.Create(shop,new Place("Test",40.0,40.0),List.of(new OrderService.Line(item,1)));
        AuthService.Tokens customer;
        UUID pending,active,failed,waiting;
        try(var app=start(pg.getJdbcUrl(),0)) {
            customer=app.getBean(AuthService.class).register("restore@example.test","Test",UUID.randomUUID().toString(),Account.Role.CUSTOMER);
            var actor=new Actor(customer.id(),"CUSTOMER");
            var db=app.getBean(JdbcClient.class);
            db.sql("""
                insert into accounts(id,email,name,password_hash,role) values
                (?,'shop@example.test','Shop','disabled','RESTAURANT'),(?,'rider@example.test','Rider','disabled','RIDER')
                """).params(shop,rider).update();
            db.sql("insert into restaurants values(?,'Shop',40,40,true)").param(shop).update();
            db.sql("insert into menu_items values(?,?,'Soup',100)").params(item,shop).update();
            db.sql("insert into riders(id,capacity,active,available) values(?,2,1,true)").param(rider).update();
            var orders=app.getBean(OrderService.class);
            pending=orders.create(actor,"pending",cart).id();
            active=orders.create(actor,"active",cart).id();
            failed=orders.create(actor,"failed",cart).id();
            waiting=orders.create(actor,"waiting",cart).id();
            db.sql("update orders set status='READY' where id<>?").param(pending).update();
            db.sql("update payments set status='SUCCEEDED' where order_id<>?").param(pending).update();
            db.sql("insert into assignments(order_id,rider_id) values(?,?)").params(active,rider).update();
            db.sql("insert into failed_dispatch_jobs(order_id) values(?)").param(failed).update();
            db.sql("insert into outbox(order_id,due,claim_id) values(?,now()+interval '1 hour',gen_random_uuid())").param(waiting).update();
            app.getBean(Locations.class).update(rider,new Locations.Ping(40.0,40.0,java.time.Instant.now()));
            assertThat(pg.execInContainer("pg_dump","-U",pg.getUsername(),"-Fc","-f","/tmp/drill.dump",pg.getDatabaseName()).getExitCode()).isZero();
        }
        long start=System.nanoTime();
        assertThat(pg.execInContainer("createdb","-U",pg.getUsername(),"restored").getExitCode()).isZero();
        assertThat(pg.execInContainer("pg_restore","--exit-on-error","-U",pg.getUsername(),"-d","restored","/tmp/drill.dump").getExitCode()).isZero();
        try(var app=start(pg.getJdbcUrl().replace("/"+pg.getDatabaseName(),"/restored"),1);
            var client=HttpClient.newHttpClient()) {
            var db=app.getBean(JdbcClient.class);
            assertThat(db.sql("select current_database()").query(String.class).single()).isEqualTo("restored");
            var base=URI.create("http://127.0.0.1:"+((WebServerApplicationContext)app).getWebServer().getPort());
            var me=HttpRequest.newBuilder(base.resolve("/api/me")).header("Authorization","Bearer "+customer.token()).build();
            assertThat(client.send(me,HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            var docs=client.send(HttpRequest.newBuilder(base.resolve("/v3/api-docs")).build(),HttpResponse.BodyHandlers.ofString());
            var paths=app.getBean(tools.jackson.databind.ObjectMapper.class).readTree(docs.body()).path("paths");
            assertThat(paths.has("/api/eval/actors") || paths.has("/api/eval/report")).isFalse();
            assertThat(paths.valueStream().mapToInt(path->path.size()).sum()).isEqualTo(37);
            assertThat(app.getBean(OrderService.class).create(new Actor(customer.id(),"CUSTOMER"),"pending",cart).id()).isEqualTo(pending);
            assertThat(db.sql("select status from payments where order_id=?").param(pending).query(String.class).single()).isEqualTo("PENDING");
            assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isOne();
            assertThat(db.sql("select order_id from assignments where rider_id=?").param(rider).query(UUID.class).single()).isEqualTo(active);
            assertThat(db.sql("select order_id from failed_dispatch_jobs").query(UUID.class).single()).isEqualTo(failed);
            var locations=app.getBean(Locations.class);
            assertThat(locations.latest(rider)).isEmpty();
            locations.update(rider,new Locations.Ping(40.0,40.0,java.time.Instant.now()));
            var tracking=app.getBean(live.tomato.tracking.TrackingService.class);
            var actor=new Actor(customer.id(),"CUSTOMER");
            assertThat(tracking.snapshot(actor,active).delay()).contains("awaiting pickup");
            assertThat(tracking.snapshot(actor,failed).rider_id()).isNull();
            db.sql("update outbox set due=now() where order_id=?").param(waiting).update();
            await().atMost(Duration.ofSeconds(30)).untilAsserted(()->assertThat(app.getBean(DispatchService.class)
                .pending(rider)).extracting(row->row.get("order_id")).containsExactly(waiting));
            System.out.println("RESTORE seconds="+Duration.ofNanos(System.nanoTime()-start).toSeconds());
            verifyParkingDuringContention(app,db,pending);
        }
    }

    private void verifyParkingDuringContention(ConfigurableApplicationContext app,JdbcClient db,UUID order) throws Exception {
        var broker=app.getBean(org.springframework.amqp.rabbit.core.RabbitTemplate.class);
        db.sql("update orders set status='READY',updated_at=now() where id=?").param(order).update();
        org.springframework.amqp.core.Message parked;
        // Keep the order inaccessible to both listeners beyond their retry budgets.
        try(var connection=app.getBean(javax.sql.DataSource.class).getConnection()) {
            connection.setAutoCommit(false);
            try(var lock=connection.prepareStatement("select id from orders where id=? for update")) {
                lock.setObject(1,order);
                lock.execute();
                broker.convertAndSend("","dispatch",order.toString());
                parked=broker.receive("dispatch.parked",45000);
                assertThat(parked).isNotNull();
            } finally { connection.rollback(); }
        }
        // Redelivering the same incident must create a single failure and notification.
        broker.send("","dispatch.failed",parked);
        broker.send("","dispatch.failed",parked);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(()->assertThat(
            db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(order).query(Integer.class).single()).isOne());
        assertThat(db.sql("select count(*) from notifications where order_id=? and kind='DISPATCH_FAILURE'")
            .param(order).query(Integer.class).single()).isOne();
    }
}
