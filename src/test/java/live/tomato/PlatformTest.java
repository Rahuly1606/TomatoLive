package live.tomato;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlatformTest {
    @Container static PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>("postgres:16-alpine");
    @Container static GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static RabbitMQContainer rabbit=new RabbitMQContainer("rabbitmq:3.13-management-alpine");
    static final String secret=Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes());
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url",postgres::getJdbcUrl);
        p.add("spring.datasource.username",postgres::getUsername);
        p.add("spring.datasource.password",postgres::getPassword);
        p.add("spring.rabbitmq.addresses",rabbit::getAmqpUrl);
        p.add("spring.data.redis.url",()->"redis://"+redis.getHost()+":"+redis.getMappedPort(6379));
        p.add("tomato.jwt-secret",()->secret);
        p.add("tomato.webhook-secret",()->secret);
    }
    @Autowired TestRestTemplate http;
    @Autowired live.tomato.auth.AuthService auth;
    @Autowired live.tomato.order.OrderService orders;
    @Autowired live.tomato.rider.Locations locations;
    @Autowired live.tomato.dispatch.DispatchService dispatch;
    @Autowired live.tomato.payment.WebhookService payments;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient db;
    @Autowired org.springframework.security.oauth2.jwt.JwtEncoder encoder;
    @Autowired org.springframework.security.oauth2.jwt.JwtDecoder decoder;
    @Test void paidOrderDispatchAndConcurrentAcceptance() throws Exception {
        var customer=auth.register("c@example.test","Customer","long-test-password",live.tomato.auth.Account.Role.CUSTOMER);
        var restaurant=auth.register("s@example.test","Restaurant","long-test-password",live.tomato.auth.Account.Role.RESTAURANT);
        var rider=auth.register("r@example.test","Rider","long-test-password",live.tomato.auth.Account.Role.RIDER);
        UUID item=UUID.randomUUID();
        db.sql("insert into restaurants values(?,'Shop',16.5,80.6,true)").param(restaurant.id()).update();
        db.sql("insert into menu_items values(?,?,'Soup',10000)").params(item,restaurant.id()).update();
        db.sql("insert into riders(id,capacity,available) values(?,1,true)").param(rider.id()).update();
        locations.update(rider.id(),new live.tomato.rider.Locations.Ping(16.501,80.601,java.time.Instant.now()));
        var c=new live.tomato.common.Actor(customer.id(),"CUSTOMER");
        var s=new live.tomato.common.Actor(restaurant.id(),"RESTAURANT");
        var r=new live.tomato.common.Actor(rider.id(),"RIDER");
        var body=new live.tomato.order.OrderService.Create(s.id(),new live.tomato.restaurant.CatalogController.Place("Home",16.52,80.62),
            List.of(new live.tomato.order.OrderService.Line(item,1)));
        var order=orders.create(c,"repeat",body);
        assertThat(orders.create(c,"repeat",body)).isEqualTo(order);
        var another=new live.tomato.order.OrderService.Create(s.id(),body.destination(),List.of(new live.tomato.order.OrderService.Line(item,2)));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->orders.create(c,"repeat",another)).hasMessageContaining("409");
        var other=new live.tomato.common.Actor(UUID.randomUUID(),"CUSTOMER");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->orders.details(other,order.id())).hasMessageContaining("404");
        var cancelled=orders.create(c,"cancel",body);
        orders.change(c,cancelled.id(),new live.tomato.order.OrderService.Change("CANCELLED","Customer request"));
        assertThat(orders.details(c,cancelled.id())).containsEntry("status","CANCELLED");
        var accept=new live.tomato.order.OrderService.Change("ACCEPTED",null);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->orders.change(s,order.id(),accept)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        String event="{\"id\":\"evt1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""+order.id()+"\",\"amount\":"+order.total()+"}}";
        String declined=event.replace("evt1","evt0").replace("payment.succeeded","payment.failed");
        payments.receive(signature(declined),declined.getBytes());
        assertThat(orders.details(c,order.id())).containsEntry("payment_status","FAILED");
        String wrong=event.replace(Long.toString(order.total()),"1");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->payments.receive(signature(wrong),wrong.getBytes())).hasMessageContaining("409");
        String sig=signature(event);
        payments.receive(sig,event.getBytes());
        payments.receive(sig,event.getBytes());
        assertThat(db.sql("select count(*) from webhook_events where order_id=?").param(order.id()).query(Long.class).single()).isEqualTo(2);
        orders.change(s,order.id(),accept);
        orders.change(s,order.id(),new live.tomato.order.OrderService.Change("READY",null));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).until(()->!dispatch.pending(r.id()).isEmpty());
        UUID offer=(UUID)dispatch.pending(r.id()).getFirst().get("offer_id");
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<Boolean> compete=()->{
                try { dispatch.decide(r.id(),offer,true); return true; }
                catch(org.springframework.web.server.ResponseStatusException e) { return false; }
            };
            var results=pool.invokeAll(List.of(compete,compete));
            assertThat(List.of(results.get(0).get(),results.get(1).get())).containsExactlyInAnyOrder(true,false);
        }
        String trackingUrl=http.getRootUri()+"/api/orders/"+order.id()+"/track";
        var streamRequest=java.net.http.HttpRequest.newBuilder(java.net.URI.create(trackingUrl))
            .header("Authorization","Bearer "+customer.token()).build();
        var response=java.net.http.HttpClient.newHttpClient().send(streamRequest,java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(response.body()))) {
            assertThat(reader.readLine()).isEqualTo("event: snapshot");
            locations.update(r.id(),new live.tomato.rider.Locations.Ping(16.519,80.619,java.time.Instant.now()));
            orders.change(r,order.id(),new live.tomato.order.OrderService.Change("PICKED_UP",null));
            var changeEvents=java.util.concurrent.CompletableFuture.supplyAsync(()->{
                Set<String> events=new HashSet<>();
                try {
                    String line;
                    while(!events.containsAll(Set.of("event: order_status","event: rider_location","event: eta_updated")) && (line=reader.readLine())!=null)
                        if(line.startsWith("event:")) events.add(line);
                } catch(java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                return events;
            });
            assertThat(changeEvents.get(12,java.util.concurrent.TimeUnit.SECONDS)).contains("event: rider_location","event: eta_updated","event: order_status");
        }
        orders.change(r,order.id(),new live.tomato.order.OrderService.Change("DELIVERED",null));
        assertThat(orders.details(c,order.id())).containsEntry("status","DELIVERED");
        HttpHeaders headers=new HttpHeaders();
        headers.setBearerAuth(customer.token());
        var support=http.exchange("/api/support/ask",HttpMethod.POST,new HttpEntity<>(Map.of("order_id",order.id(),"question","Where is my order?"),headers),Map.class);
        assertThat(support.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(support.getBody().get("answer").toString()).contains("DELIVERED");
        var stream=http.exchange("/api/orders/"+order.id()+"/track",HttpMethod.GET,new HttpEntity<>(headers),String.class);
        assertThat(stream.getBody()).contains("event: snapshot","event: delivery_completed");
        assertThat(db.sql("select active from riders where id=?").param(r.id()).query(Integer.class).single()).isZero();
    }
    @Test void sessionRotationAndRoleBoundary() {
        var body=Map.of("email","alice@example.test","password","secure-example-password","role","CUSTOMER","name","Alice");
        var registration=http.postForEntity("/api/auth/register",body,Map.class);
        assertThat(registration.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.postForEntity("/api/auth/register",body,Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var login=http.postForObject("/api/auth/login",Map.of("email",body.get("email"),"password",body.get("password")),Map.class);
        var original=decoder.decode((String)login.get("token"));
        var expired=org.springframework.security.oauth2.jwt.JwtClaimsSet.builder().claims(claims->claims.putAll(original.getClaims()))
            .issuedAt(java.time.Instant.now().minusSeconds(1800)).expiresAt(java.time.Instant.now().minusSeconds(300)).build();
        var token=encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(
            org.springframework.security.oauth2.jwt.JwsHeader.with(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256).build(),expired)).getTokenValue();
        org.assertj.core.api.Assertions.assertThatThrownBy(()->decoder.decode(token)).isInstanceOf(org.springframework.security.oauth2.jwt.JwtException.class);
        HttpHeaders headers=new HttpHeaders();
        headers.setBearerAuth((String)login.get("token"));
        assertThat(http.exchange("/api/admin/users",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var refresh=Map.of("refresh_token",login.get("refresh_token"));
        assertThat(http.postForEntity("/api/auth/refresh",refresh,Map.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.postForEntity("/api/auth/refresh",refresh,String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.exchange("/api/auth/logout",HttpMethod.POST,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        headers.setBearerAuth("invalid");
        assertThat(http.exchange("/api/me",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        var fresh=http.postForObject("/api/auth/login",Map.of("email",body.get("email"),"password",body.get("password")),Map.class);
        headers.setBearerAuth((String)fresh.get("token"));
        assertThat(http.exchange("/api/auth/logout",HttpMethod.POST,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.exchange("/api/me",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
    @Test void locationFreshnessUsesDeviceTimeAndRedisExpiry() {
        UUID id=UUID.randomUUID();
        var now=java.time.Instant.now();
        locations.update(id,new live.tomato.rider.Locations.Ping(16.5,80.6,now.minusMillis(59000)));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->locations.update(id,new live.tomato.rider.Locations.Ping(16.51,80.61,now.minusMillis(59500)))).hasMessageContaining("409");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->locations.latest(id).isEmpty());
        org.assertj.core.api.Assertions.assertThatThrownBy(()->locations.update(id,new live.tomato.rider.Locations.Ping(16.51,80.61,now.minusSeconds(70)))).hasMessageContaining("409");
    }
    @Test void nearestEligibleRiderAndExpiryRedispatch() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Test',40,40,true)").param(shop).update();
        UUID offline=fixtureRider(false,40.0001), nearest=fixtureRider(true,40.001), next=fixtureRider(true,40.01);
        UUID order=fixtureReady(shop,customer);
        dispatch.search(order);
        assertThat(dispatch.pending(offline)).isEmpty();
        UUID offer=(UUID)dispatch.pending(nearest).getFirst().get("offer_id");
        assertThat(db.sql("select extract(epoch from expires_at-created_at) from offers where id=?").param(offer).query(Double.class).single()).isBetween(29.99,30.01);
        db.sql("update offers set expires_at=clock_timestamp()-interval '1 second' where id=?").param(offer).update();
        org.assertj.core.api.Assertions.assertThatThrownBy(()->dispatch.decide(nearest,offer,true)).hasMessageContaining("409");
        dispatch.expire();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).until(()->!dispatch.pending(next).isEmpty());
        dispatch.decide(next,(UUID)dispatch.pending(next).getFirst().get("offer_id"),false);
        assertThat(db.sql("select status from offers where id=?").param(offer).query(String.class).single()).isEqualTo("EXPIRED");
        assertThat(db.sql("select count(*) from assignments where order_id=?").param(order).query(Long.class).single()).isZero();
    }
    @Test void concurrentOrdersCannotConsumeSameCapacitySlot() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER"), rider=fixtureRider(true,-30.0);
        db.sql("insert into restaurants values(?,'Test',-30,40,true)").param(shop).update();
        var offers=new ArrayList<UUID>();
        for(int i=0;i<2;i++) {
            UUID order=fixtureReady(shop,customer), offer=UUID.randomUUID();
            db.sql("insert into offers(id,order_id,rider_id,status) values(?,?,?,'PENDING')").params(offer,order,rider).update();
            offers.add(offer);
        }
        var start=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var results=offers.stream().map(offer->pool.submit(()->{
                start.await();
                try { dispatch.decide(rider,offer,true); return true; }
                catch(org.springframework.web.server.ResponseStatusException e) { return false; }
            })).toList();
            start.countDown();
            assertThat(List.of(results.get(0).get(),results.get(1).get())).containsExactlyInAnyOrder(true,false);
        }
        assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isEqualTo(1);
    }
    UUID fixtureAccount(String role) {
        UUID id=UUID.randomUUID();
        db.sql("insert into accounts(id,email,name,password_hash,role) values(?,?,'Fixture','disabled-login',?)").params(id,id+"@example.test",role).update();
        return id;
    }
    @Test void concurrentOrderRetriesShareOneCommittedResponse() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER"), item=UUID.randomUUID();
        db.sql("insert into restaurants values(?,'Shop',20,20,true)").param(shop).update();
        db.sql("insert into menu_items values(?,?,'Lunch',5000)").params(item,shop).update();
        var actor=new live.tomato.common.Actor(customer,"CUSTOMER");
        var order=new live.tomato.order.OrderService.Create(shop,new live.tomato.restaurant.CatalogController.Place("Door",20.1,20.1),
            List.of(new live.tomato.order.OrderService.Line(item,1)));
        var start=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var requests=java.util.stream.IntStream.range(0,8).mapToObj(i->pool.submit(()->{
                start.await();return orders.create(actor,"shared-key",order);
            })).toList();
            start.countDown();
            var first=requests.getFirst().get();
            for(var request:requests) assertThat(request.get()).isEqualTo(first);
        }
        assertThat(db.sql("select count(*) from orders where customer_id=?").param(customer).query(Long.class).single()).isEqualTo(1);
    }
    String signature(String event) throws Exception {
        long ts=java.time.Instant.now().getEpochSecond();
        var mac=javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(),"HmacSHA256"));
        return "t="+ts+",v1="+HexFormat.of().formatHex(mac.doFinal((ts+"."+event).getBytes()));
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
}
