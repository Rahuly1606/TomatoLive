package live.tomato;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import static org.awaitility.Awaitility.await;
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
class PlatformTest {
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

    @Test void testOverridesPreventInheritedCredentialsAndBootstrap(@Autowired org.springframework.core.env.Environment env) {
        assertThat(env.getProperty("OPENAI_API_KEY","").isEmpty()).isTrue();
        assertThat(env.getProperty("GROQ_API_KEY","").isEmpty()).isTrue();
        assertThat(env.getProperty("tomato.bootstrap-admin",Boolean.class)).isFalse();
        assertThat(env.matchesProfiles("production")).isFalse();
    }
    @Autowired live.tomato.auth.AuthService auth;
    @Autowired live.tomato.order.OrderService orders;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    live.tomato.rider.Locations locations;
    @Autowired live.tomato.dispatch.DispatchService dispatch;
    @Autowired live.tomato.payment.WebhookService payments;
    @Autowired org.springframework.jdbc.core.simple.JdbcClient db;
    @Autowired org.springframework.security.oauth2.jwt.JwtEncoder encoder;
    @Autowired org.springframework.security.oauth2.jwt.JwtDecoder decoder;
    @Test void profileRetainsOmittedAndNullPhoneAndSupportsExplicitRemoval() {
        var headers=new HttpHeaders();
        headers.setBearerAuth(auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER).token());
        headers.setContentType(MediaType.APPLICATION_JSON);
        String phone="1234567890";
        for(String value:List.of(",\"phone\":\""+phone+"\"","",",\"phone\":null")) {
            var edit=new HttpEntity<>("{\"name\":\"Customer\""+value+"}",headers);
            assertThat(http.exchange("/api/me",HttpMethod.PATCH,edit,String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(http.exchange("/api/me",HttpMethod.GET,new HttpEntity<>(headers),Map.class)
                .getBody().get("phone")).isEqualTo(phone);
        }
        var bad=new HttpEntity<>(Map.of("name","Customer","phone","invalid"),headers);
        assertThat(http.exchange("/api/me",HttpMethod.PATCH,bad,String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var clear=new HttpEntity<>(Map.of("name","Customer","phone",""),headers);
        assertThat(http.exchange("/api/me",HttpMethod.PATCH,clear,String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.exchange("/api/me",HttpMethod.GET,new HttpEntity<>(headers),Map.class)
            .getBody().get("phone")).isNull();
    }

    @Test void riderSetupHasStableFieldsAndCapacityEditsPreserveAvailability() {
        var rider=auth.createEvaluationSession(live.tomato.auth.Account.Role.RIDER);
        String path="/api/riders/"+rider.id()+"/availability";
        var headers=new HttpHeaders();
        headers.setBearerAuth(rider.token());
        var initial=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class).getBody();
        assertThat(initial.size()).isEqualTo(6);
        assertThat(initial.path("capacity").asInt(-1)).isZero();
        assertThat(initial.path("completed_deliveries").asInt(-1)).isZero();
        for(var change:List.<Map<String,Object>>of(Map.of("capacity",1),Map.of("capacity",2,"available",true),
                Map.of("capacity",3),Map.of("capacity",4,"available",false))) {
            http.put(path,new HttpEntity<>(change,headers));
            var result=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class).getBody();
            assertThat(result.propertyNames()).isEqualTo(initial.propertyNames());
            assertThat(result.path("capacity").asInt()).isEqualTo((int)change.get("capacity"));
            assertThat(result.path("available").asBoolean()).isEqualTo(Set.of(2,3).contains(change.get("capacity")));
        }
    }

    @Test void restaurantLocationEditsPreserveAvailability() {
        var shop=auth.createEvaluationSession(live.tomato.auth.Account.Role.RESTAURANT);
        var headers=new HttpHeaders();
        headers.setBearerAuth(shop.token());
        for(int i=0;i<3;i++) {
            var body=new HashMap<String,Object>();
            body.put("place",Map.of("address","Kitchen "+i,"latitude",16.5,"longitude",80.6));
            if(i==1) body.put("available",true);
            http.put("/api/restaurants/me",new HttpEntity<>(body,headers));
            assertThat(db.sql("select address,available from restaurants where id=?").param(shop.id()).query().singleRow())
                .containsEntry("address","Kitchen "+i).containsEntry("available",i>0);
        }
    }

    @Test void homepageRedirectKeepsApiAuthentication() throws Exception {
        var root=java.net.URI.create(http.getRootUri()+"/");
        try(var client=java.net.http.HttpClient.newHttpClient()) {
            for(String method:List.of("GET","HEAD")) {
                var request=java.net.http.HttpRequest.newBuilder(root)
                    .method(method,java.net.http.HttpRequest.BodyPublishers.noBody()).build();
                var response=client.send(request,java.net.http.HttpResponse.BodyHandlers.discarding());
                assertThat(response.statusCode()).isEqualTo(302);
                assertThat(root.resolve(response.headers().firstValue("Location").orElseThrow())).isEqualTo(root.resolve("/docs"));
            }
        }
        for(String path:List.of("/api/orders","/api/me","/api/admin/stats"))
            assertThat(http.getForEntity(path,String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(http.postForEntity("/",null,String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test void evaluationActorsAndHttpAuthorization() {
        var actors=http.postForObject("/api/eval/actors",Map.of("riders",1,"customers",1,"restaurants",1,
            "rider_capacity",2,"near",Map.of("lat",12.0,"lng",77.0)),tools.jackson.databind.JsonNode.class);
        var rider=actors.path("riders").get(0);
        var headers=new HttpHeaders();
        headers.setBearerAuth(rider.path("token").asText());
        String path="/api/riders/"+rider.path("id").asText();
        var availability=http.exchange(path+"/availability",HttpMethod.GET,new HttpEntity<>(headers),Map.class);
        assertThat(availability.getBody().get("online")).isEqualTo(true);
        assertThat(availability.getBody().get("capacity")).isEqualTo(2);
        var invalid=Map.of("latitude",91,"longitude",77,"timestamp",java.time.Instant.now().toString());
        assertThat(http.postForEntity(path+"/location",new HttpEntity<>(invalid,headers),String.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        headers.setBearerAuth(actors.path("customers").get(0).path("token").asText());
        assertThat(http.exchange(path+"/offers",HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(http.getForEntity("/v3/api-docs",String.class).getBody()).contains("/api/orders/{id}/track","/api/payments/webhook");
    }



    @Test void rollbackSuppressesCommittedOutcome(@Autowired org.springframework.transaction.PlatformTransactionManager manager) {
        var transaction=new org.springframework.transaction.support.TransactionTemplate(manager);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        transaction.executeWithoutResult(status->{
            live.tomato.common.Committed.run(calls::incrementAndGet);
            status.setRollbackOnly();
        });
        assertThat(calls.get()).isZero();
        transaction.executeWithoutResult(status->{
            live.tomato.common.Committed.run(calls::incrementAndGet);
            assertThat(calls.get()).isZero();
        });
        assertThat(calls.get()).isOne();
    }

    @Test void operationsDelayIsAdminOnlyAndMatchesTracking(
            @Autowired org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder passwords,
            @Autowired live.tomato.tracking.TrackingService tracking) {
        UUID admin=fixtureAccount("ADMIN"), shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        String password=UUID.randomUUID().toString();
        db.sql("update accounts set password_hash=? where id=?").params(passwords.encode(password),admin).update();
        db.sql("insert into restaurants values(?,'Test',20,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,customer);
        db.sql("insert into payments(order_id,status) values(?,'SUCCEEDED')").param(order).update();
        db.sql("update orders set status='ACCEPTED',updated_at=now()-interval '16 minutes' where id=?").param(order).update();
        String path="/api/admin/orders/"+order+"/delay";
        var headers=new HttpHeaders();
        headers.setBearerAuth(auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER).token());
        assertThat(http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        headers.setBearerAuth(auth.login(admin+"@example.test",password).token());
        var response=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("category").asText()).isEqualTo("PREPARATION_OVERDUE");
        var snapshot=tracking.snapshot(new live.tomato.common.Actor(customer,"CUSTOMER"),order);
        assertThat(response.getBody().path("reason").asText()).isEqualTo(snapshot.delay());
        assertThat(response.getBody().size()).isEqualTo(4);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            tracking.snapshot(new live.tomato.common.Actor(UUID.randomUUID(),"CUSTOMER"),order)).hasMessageContaining("404");
    }

    @Test void apiFailuresHaveServerGeneratedRequestIdsAndPreserveProtocolHeaders() {
        var denied=http.getForEntity("/api/me",tools.jackson.databind.JsonNode.class);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(denied.getHeaders().getFirst("WWW-Authenticate")).isEqualTo("Bearer");
        var id=UUID.fromString(denied.getHeaders().getFirst("X-Request-ID"));
        var headers=adminHeaders();
        headers.set("X-Request-ID",id.toString());
        var wrong=http.exchange("/api/me",HttpMethod.POST,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class);
        assertThat(wrong.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(wrong.getHeaders().getAllow()).contains(HttpMethod.GET);
        assertThat(UUID.fromString(wrong.getHeaders().getFirst("X-Request-ID"))).isNotEqualTo(id);
        assertThat(wrong.getBody().path("error").asText()).isEqualTo("METHOD_NOT_ALLOWED");
        assertThat(wrong.getBody().path("message").asText()).isNotBlank();
        headers.setContentType(MediaType.TEXT_PLAIN);
        var unsupported=http.postForEntity("/api/auth/login",new HttpEntity<>("invalid",headers),tools.jackson.databind.JsonNode.class);
        assertThat(unsupported.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat(unsupported.getBody().path("error").asText()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
    }

    private String badInput(String path,HttpMethod method,HttpHeaders headers,Object body) {
        var response=http.exchange(path,method,new HttpEntity<>(body,headers),tools.jackson.databind.JsonNode.class);
        assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.BAD_REQUEST);
        var error=response.getBody();
        assertThat(error.size()).isEqualTo(5);
        assertThat(error.path("timestamp").asText()).isNotBlank();
        assertThat(error.path("status").asInt()).isEqualTo(400);
        assertThat(error.path("error").asText()).isEqualTo("BAD_REQUEST");
        assertThat(error.path("path").asText()).isEqualTo(path.split("[?]")[0]);
        return error.path("message").asText();
    }

    @Test void registrationErrorsExplainLimitsWithoutEchoingCredentials() {
        var headers=new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String path="/api/auth/register";
        var input=new HashMap<>(Map.of("email","demo@example.test","name","Demo","role","CUSTOMER","password","shortSecret"));
        assertThat(badInput(path,HttpMethod.POST,headers,input))
            .isEqualTo("password must contain between 12 and 72 characters");
        input.put("name"," ");
        input.put("email","not-an-email");
        assertThat(badInput(path,HttpMethod.POST,headers,input)).contains("email","name is required","password")
            .doesNotContain("shortSecret","not-an-email");
        input.put("role","unknown-role");
        assertThat(badInput(path,HttpMethod.POST,headers,input)).contains("role","CUSTOMER","RESTAURANT","RIDER")
            .doesNotContain("unknown-role","shortSecret");
        assertThat(badInput(path,HttpMethod.POST,headers,"{broken")).contains("JSON").doesNotContain("broken");
    }

    @Test void validationIdentifiesNestedFieldsHeadersAndParameterTypes() {
        var token=auth.register(UUID.randomUUID()+"@example.test","Validation",UUID.randomUUID().toString(),
            live.tomato.auth.Account.Role.CUSTOMER);
        var headers=new HttpHeaders();
        headers.setBearerAuth(token.token());
        headers.setContentType(MediaType.APPLICATION_JSON);
        var cart=Map.of("restaurant_id",UUID.randomUUID(),"destination",Map.of("address","Test","latitude",90,"longitude",80),
            "items",List.of(Map.of("item_id",UUID.randomUUID(),"quantity",0)));
        assertThat(badInput("/api/orders",HttpMethod.POST,headers,cart)).contains("Idempotency-Key");
        headers.set("Idempotency-Key","test-validation");
        assertThat(badInput("/api/orders",HttpMethod.POST,headers,cart)).contains("destination.latitude","items[0].quantity");
        assertThat(badInput("/api/orders",HttpMethod.POST,headers,Map.of("restaurant_id","bad-id")))
            .contains("restaurant_id","UUID").doesNotContain("bad-id");
        assertThat(badInput("/api/orders/not-a-uuid",HttpMethod.GET,headers,null)).contains("id","UUID");
        assertThat(badInput("/api/orders?page=abc",HttpMethod.GET,headers,null)).contains("page","integer");
        assertThat(badInput("/api/payments/webhook",HttpMethod.POST,headers,"{}")).contains("X-Signature");
    }

    @Test void signedWebhookExplainsInvalidFieldsOnlyAfterVerification() throws Exception {
        var headers=new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String body="{\"id\":\"demo\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\""+UUID.randomUUID()+"\",\"amount\":\"invalid\"}}";
        headers.set("X-Signature",signature(body));
        assertThat(badInput("/api/payments/webhook",HttpMethod.POST,headers,body)).contains("data.amount","integer");
        assertThat(http.postForEntity("/api/payments/webhook",new HttpEntity<>(body+" ",headers),String.class)
            .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test void adminPagesBreakTimestampTiesById() {
        var headers=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT"),customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Test',74,40,true)").param(shop).update();
        db.sql("""
            insert into orders(id,restaurant_id,customer_id,address,latitude,longitude,pickup_lat,pickup_lng,
                subtotal,tax,delivery,total,status,created_at)
            select gen_random_uuid(),?,?,'Test',74,40,74,40,100,5,0,105,'DELIVERED',now()+interval '1 minute'
            from generate_series(1,101)
            """).params(shop,customer).update();
        var expected=db.sql("select id from orders where restaurant_id=? order by id").param(shop).query(UUID.class).list();
        var actual=new ArrayList<UUID>();
        for(int page=0;page<2;page++) {
            var result=http.exchange("/api/admin/orders?page="+page,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class);
            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
            for(var order:result.getBody()) if(shop.toString().equals(order.path("restaurant_id").asText()))
                actual.add(UUID.fromString(order.path("id").asText()));
        }
        assertThat(actual).containsExactlyElementsOf(expected);
        long initial=db.sql("insert into dispatch_attempts(order_id,reason) values(?,'EXPIRED') returning id")
            .param(expected.getFirst()).query(Long.class).single();
        long boundary=db.sql("insert into dispatch_attempts(order_id,reason) values(?,'EXPIRED') returning id")
            .param(expected.getFirst()).query(Long.class).single();
        db.sql("insert into dispatch_attempts(order_id,reason) values(?,'EXPIRED')").param(expected.getFirst()).update();
        var attempts=http.exchange("/api/admin/attempts?before="+boundary,HttpMethod.GET,
            new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class);
        assertThat(attempts.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(attempts.getBody().valueStream().map(row->row.path("id").asLong()).toList())
            .contains(initial).allMatch(value->value<boundary);
        var actor=new live.tomato.common.Actor(customer,"CUSTOMER");
        var anchor=(UUID)orders.list(actor,0,"").getLast().get("id");
        fixtureReady(shop,customer);
        db.sql("update orders set created_at=now()+interval '2 minutes' where restaurant_id=? and status='READY'").param(shop).update();
        assertThat(orders.list(actor,0,"",anchor)).extracting(row->row.get("id")).containsExactly(expected.getLast());
        var stranger=new live.tomato.common.Actor(fixtureAccount("CUSTOMER"),"CUSTOMER");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->orders.list(stranger,0,"",anchor)).hasMessageContaining("404");
    }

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
        var body=new live.tomato.order.OrderService.Create(s.id(),new live.tomato.common.Place("Home",16.52,80.62),
            List.of(new live.tomato.order.OrderService.Line(item,1)));
        var order=orders.create(c,"repeat",body);
        var streamingClient=java.net.http.HttpClient.newHttpClient();
        var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create(http.getRootUri()+"/api/orders/"+order.id()+"/track"))
            .header("Authorization","Bearer "+customer.token()).build();
        try(var executor=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var release=new java.util.concurrent.CountDownLatch(1);
            var connected=new java.util.concurrent.CountDownLatch(50);
            var streams=java.util.stream.IntStream.range(0,50).mapToObj(i->executor.submit(()->{
                var response=streamingClient.send(request,java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(response.body()))) {
                    assertThat(reader.readLine()).isEqualTo("event: snapshot");
                    assertThat(reader.readLine()).contains(order.id().toString());
                    connected.countDown();
                    release.await(30,java.util.concurrent.TimeUnit.SECONDS);
                }
                return response.statusCode();
            })).toList();
            try {
                assertThat(connected.await(25,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            } finally { release.countDown(); }
            for(var stream:streams) assertThat(stream.get()).isEqualTo(200);
        } finally { streamingClient.close(); }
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
    @Test void concurrentPaymentReplayAndDelayedFailure() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Test',10,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,customer);
        db.sql("update orders set status='PLACED' where id=?").param(order).update();
        db.sql("insert into payments(order_id,status) values(?,'PENDING')").param(order).update();
        String eventId=UUID.randomUUID().toString();
        String event="""
            {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":105}}
            """.formatted(eventId,order);
        var start=new java.util.concurrent.CountDownLatch(1);
        String signed=signature(event);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var requests=java.util.stream.IntStream.range(0,2).mapToObj(i -> pool.submit(() -> {
                start.await();
                payments.receive(signed,event.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return true;
            })).toList();
            start.countDown();
            for(var request:requests) request.get(15,java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(db.sql("select count(*) from webhook_events where order_id=?").param(order).query(Integer.class).single()).isOne();
        String delayed=event.replace(eventId,UUID.randomUUID().toString()).replace("payment.succeeded","payment.failed");
        payments.receive(signature(delayed),delayed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(db.sql("select event_id from payments where order_id=? and status='SUCCEEDED'")
            .param(order).query(String.class).single()).isEqualTo(eventId);
    }

    @Test void dispatchRadiusFiltersFreshRiders(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        UUID rider=fixtureRider(true,55.02);
        var local=new live.tomato.rider.Locations(cache,1);
        assertThat(locations.nearby(55,40)).contains(rider.toString());
        assertThat(local.nearby(55,40)).doesNotContain(rider.toString());
        assertThat(local.nearby(55.02,40)).contains(rider.toString());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new live.tomato.rider.Locations(cache,0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void waitingRiderReceivesCommittedOffer() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Test',-47,40,true)").param(shop).update();
        UUID rider=fixtureRider(true,-47), order=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        try(var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var response=workers.submit(()->dispatch.waitForOffer(rider));
            assertThat(dispatch.pending(rider)).isEmpty();
            dispatch.search(order);
            var offers=response.get(6,java.util.concurrent.TimeUnit.SECONDS);
            assertThat(offers).hasSize(1);
            assertThat(offers.getFirst().get("order_id")).isEqualTo(order);
            assertThat(dispatch.waitForOffer(rider)).isEqualTo(offers);
        }
    }

    @Test void duplicateWorkersAndOfflineAcceptance(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Test',-50,40,true)").param(shop).update();
        UUID rider=fixtureRider(true,-50), order=fixtureReady(shop,customer);
        var start=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var workers=java.util.stream.IntStream.range(0,2).mapToObj(i -> pool.submit(() -> {
                start.await();
                dispatch.search(order);
                return true;
            })).toList();
            start.countDown();
            for(var worker:workers) worker.get(15,java.util.concurrent.TimeUnit.SECONDS);
        }
        var offers=dispatch.pending(rider);
        assertThat(offers).hasSize(1);
        UUID offer=(UUID)offers.getFirst().get("offer_id");
        cache.delete("location:"+rider);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> dispatch.decide(rider,offer,true))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class).hasMessageContaining("409");
        assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from assignments where order_id=?").param(order).query(Integer.class).single()).isZero();
    }

    @Test void locationFreshnessUsesDeviceTimeAndRedisExpiry() {
        UUID id=UUID.randomUUID();
        var now=java.time.Instant.now();
        locations.update(id,new live.tomato.rider.Locations.Ping(16.5,80.6,now.minusMillis(59000)));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->locations.update(id,new live.tomato.rider.Locations.Ping(16.51,80.61,now.minusMillis(59500)))).hasMessageContaining("409");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(()->locations.latest(id).isEmpty());
        org.assertj.core.api.Assertions.assertThatThrownBy(()->locations.update(id,new live.tomato.rider.Locations.Ping(16.51,80.61,now.minusSeconds(70)))).hasMessageContaining("409");
    }
    @Test void denseDispatchChecksBeyondTheNearestGroupForEligibilityAndSurge() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Test',70,40,true)").param(shop).update();
        var close=new ArrayList<UUID>();
        for(int i=1;i<=66;i++) close.add(fixtureRider(false,70+i*0.0001));
        UUID far=fixtureRider(true,70.01);
        var window=locations.nearest(70,40);
        assertThat(window.truncated()).isTrue();
        assertThat(window.ids().split(",")).hasSize(64).doesNotContain(far.toString());
        assertThat(locations.nearby(70,40)).hasSize(67);
        dispatch.search(fixtureReady(shop,customer));
        assertThat(dispatch.pending(far)).hasSize(1);
        db.sql("update riders set available=true where id in (:ids)").param("ids",close).update();
        UUID first=fixtureReady(shop,customer);
        for(int i=0;i<64;i++) fixtureReady(shop,customer);
        dispatch.search(first);
        assertThat(dispatch.pending(close.getFirst())).hasSize(1);
        assertThat(db.sql("select surge from dispatch_attempts where order_id=?").param(first).query(Boolean.class).single()).isFalse();
    }

    @Test void scopedOrderPagesPreserveFiltersOrderingAndResponseFields() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER"), rider=fixtureRider(false,73);
        db.sql("insert into restaurants values(?,'Test',73,40,true)").param(shop).update();
        UUID done=fixtureReady(shop,customer), active=fixtureReady(shop,customer), other=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("update orders set status='DELIVERED',created_at=now()-interval '1 day' where id=?").param(done).update();
        db.sql("insert into assignments(order_id,rider_id,completed_at) values(?,?,now())").params(done,rider).update();
        var buyer=new live.tomato.common.Actor(customer,"CUSTOMER");
        var rows=orders.list(buyer,-1,"");
        assertThat(rows.getFirst()).containsOnlyKeys("id","status","total","created_at");
        assertThat(rows).extracting(row->row.get("id")).containsExactly(active,done);
        assertThat(orders.list(buyer,1,"")).isEmpty();
        assertThat(orders.list(buyer,0,"ACTIVE")).extracting(row->row.get("id")).containsExactly(active);
        assertThat(orders.list(new live.tomato.common.Actor(shop,"RESTAURANT"),0,"READY"))
            .extracting(row->row.get("id")).containsExactlyInAnyOrder(active,other);
        assertThat(orders.list(new live.tomato.common.Actor(rider,"RIDER"),0,""))
            .extracting(row->row.get("id")).containsExactly(done);
        assertThat(orders.list(new live.tomato.common.Actor(fixtureAccount("ADMIN"),"ADMIN"),0,"READY"))
            .extracting(row->row.get("id")).contains(active,other);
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
    @Test void staleSelectionUsesNextFreshRiderWithoutBackoff(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Shop',-37,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        UUID first=fixtureRider(true,-37.001), second=fixtureRider(true,-37.002);
        org.mockito.Mockito.doAnswer(call->{
            cache.delete("location:"+first);
            return call.callRealMethod();
        }).when(locations).isFresh(first);
        dispatch.search(order);
        assertThat(dispatch.pending(first)).isEmpty();
        assertThat(dispatch.pending(second)).extracting(row->row.get("order_id")).containsExactly(order);
        assertThat(db.sql("select reason from dispatch_attempts where order_id=?")
            .param(order).query(String.class).list()).containsExactly("OFFERED");
        assertThat(db.sql("select count(*) from outbox where order_id=?").param(order).query(Long.class).single()).isZero();
    }
    @Test void unavailableRiderSchedulesRepeatedSearchUntilOneComesOnline() {
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Shop',-48,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("update orders set updated_at=now()-interval '2 minutes' where id=?").param(order).update();
        dispatch.recoverStrandedOrders();
        var wait=org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(45));
        wait.until(()->db.sql("select count(*) from dispatch_attempts where order_id=? and reason='NO_ELIGIBLE_RIDER'")
            .param(order).query(Long.class).single()>=2);
        UUID rider=fixtureRider(true,-48.001);
        wait.until(()->!dispatch.pending(rider).isEmpty());
        assertThat(dispatch.pending(rider)).hasSize(1);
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
    @Test void staleLocationCleanupSpansBatches(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        var stale=java.util.stream.IntStream.range(0,131).mapToObj(i->UUID.randomUUID().toString()).toList();
        for(String id:stale) cache.opsForGeo().add("tomato:riders",new org.springframework.data.geo.Point(40,-56),id);
        UUID fresh=fixtureRider(true,-56);
        assertThat(locations.nearby(-56,40)).containsExactly(fresh.toString());
        assertThat(cache.opsForZSet().score("tomato:riders",stale.getFirst())).isNull();
        assertThat(cache.opsForZSet().score("tomato:riders",stale.getLast())).isNull();
    }

    @Test void concurrentFailureDeliveryArchivesOnlyOnce(@Autowired live.tomato.dispatch.DispatchQueue queue) throws Exception {
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Test',-32,40,true)").param(shop).update();
        UUID id=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var start=new java.util.concurrent.CountDownLatch(1);
            var copies=java.util.stream.IntStream.range(0,6).mapToObj(i->pool.submit(()->{
                start.await();queue.archiveFailure(id.toString());return true;
            })).toList();
            start.countDown();
            for(var copy:copies) copy.get(10,java.util.concurrent.TimeUnit.SECONDS);
        }
        dispatch.search(id);
        db.sql("update orders set updated_at=now()-interval '2 minutes' where id=?").param(id).update();
        dispatch.recoverStrandedOrders();
        assertThat(db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(id).query(Integer.class).single()).isOne();
        assertThat(db.sql("select count(*) from notifications where order_id=? and kind='DISPATCH_FAILURE'").param(id).query(Integer.class).single()).isOne();
        assertThat(db.sql("select count(*) from outbox where order_id=?").param(id).query(Integer.class).single()).isZero();
    }

    @Test void lostDispatchRecoversAndLateFailureIsIgnored(@Autowired live.tomato.dispatch.DispatchQueue queue) {
        UUID shop=fixtureAccount("RESTAURANT"), rider=fixtureRider(true,-33);
        db.sql("insert into restaurants values(?,'Test',-33,40,true)").param(shop).update();
        UUID id=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("update orders set updated_at=now()-interval '2 minutes' where id=?").param(id).update();
        dispatch.recoverStrandedOrders();
        dispatch.recoverStrandedOrders();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).until(()->!dispatch.pending(rider).isEmpty());
        queue.archiveFailure(id.toString());
        UUID offer=(UUID)dispatch.pending(rider).getFirst().get("offer_id");
        dispatch.decide(rider,offer,true);
        queue.archiveFailure(id.toString());
        queue.receive(id.toString());
        assertThat(db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from assignments where order_id=?").param(id).query(Integer.class).single()).isOne();
        assertThat(dispatch.pending(rider)).isEmpty();
    }

    @Test void concurrentSweepersOnlyExpireEachOfferOnce() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), rider=fixtureRider(true,-34);
        db.sql("insert into restaurants values(?,'Test',-34,40,true)").param(shop).update();
        UUID customer=fixtureAccount("CUSTOMER");
        var ids=List.of(fixtureReady(shop,customer),fixtureReady(shop,customer));
        for(UUID id:ids) {
            UUID offer=UUID.randomUUID();
            db.sql("insert into offers(id,order_id,rider_id,status,expires_at) values(?,?,?,'PENDING',now()-interval '1 second')")
                .params(offer,id,rider).update();
            org.assertj.core.api.Assertions.assertThatThrownBy(()->dispatch.decide(rider,offer,true)).hasMessageContaining("409");
        }
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first=pool.submit(dispatch::expire);
            var second=pool.submit(dispatch::expire);
            first.get();second.get();
        }
        for(UUID id:ids) {
            assertThat(db.sql("select count(*) from dispatch_attempts where order_id=? and reason='EXPIRED'").param(id).query(Integer.class).single()).isOne();
            assertThat(db.sql("select count(*) from assignments where order_id=?").param(id).query(Integer.class).single()).isZero();
        }
        assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isZero();
    }

    @Test void bulkPricingPreservesValidationAndOrderSnapshots() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        UUID first=UUID.randomUUID(), second=UUID.randomUUID();
        db.sql("insert into restaurants values(?,'Shop',20,20,true)").param(shop).update();
        db.sql("insert into menu_items values(?,?,'Soup',5000),(?,?,'Rice',2500)")
            .params(first,shop,second,shop).update();
        var actor=new live.tomato.common.Actor(customer,"CUSTOMER");
        var door=new live.tomato.common.Place("Door",20.1,20.1);
        var soup=new live.tomato.order.OrderService.Line(first,2);
        var rice=new live.tomato.order.OrderService.Line(second,3);
        var missing=new live.tomato.order.OrderService.Line(UUID.randomUUID(),1);
        for(var invalid:List.of(List.of(soup,soup),List.of(rice,missing))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(()->orders.create(actor,"cart",
                new live.tomato.order.OrderService.Create(shop,door,invalid)))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining(invalid.contains(missing)?"Unknown menu item":"Duplicate item");
        }
        var order=orders.create(actor,"cart",new live.tomato.order.OrderService.Create(shop,door,List.of(rice,soup)));
        assertThat(order.total()).isEqualTo(21375);
        db.sql("update menu_items set price=6000 where id=?").param(first).update();
        assertThat(db.sql("select price*quantity from order_items where order_id=? order by price")
            .param(order.id()).query(Long.class).list()).containsExactly(7500L,10000L);
    }
    @Test void concurrentOrderRetriesShareOneCommittedResponse() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER"), item=UUID.randomUUID();
        db.sql("insert into restaurants values(?,'Shop',20,20,true)").param(shop).update();
        db.sql("insert into menu_items values(?,?,'Lunch',5000)").params(item,shop).update();
        var actor=new live.tomato.common.Actor(customer,"CUSTOMER");
        var order=new live.tomato.order.OrderService.Create(shop,new live.tomato.common.Place("Door",20.1,20.1),
            List.of(new live.tomato.order.OrderService.Line(item,1)));
        var start=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var requests=java.util.stream.IntStream.range(0,8).mapToObj(i->pool.submit(()->{
                start.await();return orders.create(actor,"shared-key",order);
            })).toList();
            start.countDown();
            var first=requests.getFirst().get();
            for(var request:requests) assertThat(request.get()).isEqualTo(first);
            // A serializer upgrade may reorder the fields of an existing order key.
            db.sql("update order_keys set payload=jsonb_pretty(payload::jsonb) where customer_id=?")
                .param(customer).update();
            assertThat(orders.create(actor,"shared-key",order)).isEqualTo(first);
        }
        assertThat(db.sql("select count(*) from orders where customer_id=?").param(customer).query(Long.class).single()).isEqualTo(1);
    }
    String signature(String event) throws Exception {
        long ts=java.time.Instant.now().getEpochSecond();
        var mac=javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(),"HmacSHA256"));
        return "t="+ts+",v1="+HexFormat.of().formatHex(mac.doFinal((ts+"."+event).getBytes()));
    }
    @Test void concurrentAcceptancesShareOneOrderedRouteVisibleOnlyToItsRider() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Route',32,40,true)").param(shop).update();
        UUID run=UUID.randomUUID();
        db.sql("update accounts set evaluation_run=? where id in (?,?)").params(run,shop,customer).update();
        var session=auth.createEvaluationSession(live.tomato.auth.Account.Role.RIDER,run);
        UUID rider=session.id();
        db.sql("insert into riders(id,available,capacity) values(?,true,2)").param(rider).update();
        locations.update(rider,new live.tomato.rider.Locations.Ping(32.0,40.0,java.time.Instant.now()));
        UUID far=fixtureReady(shop,customer), near=fixtureReady(shop,customer);
        db.sql("update orders set latitude=32.012 where id=?").param(far).update();
        db.sql("update orders set latitude=32.005 where id=?").param(near).update();
        dispatch.search(far);
        dispatch.search(near);
        var offers=dispatch.pending(rider);
        assertThat(offers).hasSize(2);
        var start=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks=offers.stream().map(f->pool.submit(()->{
                start.await();
                dispatch.decide(rider,(UUID)f.get("offer_id"),true);
                return true;
            })).toList();
            start.countDown();
            for(var task:tasks) task.get(15,java.util.concurrent.TimeUnit.SECONDS);
        }
        String path="/api/riders/"+rider+"/route";
        var headers=new HttpHeaders();
        headers.setBearerAuth(auth.createEvaluationSession(live.tomato.auth.Account.Role.RIDER).token());
        assertThat(http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        headers.setBearerAuth(session.token());
        var stops=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class).getBody();
        assertThat(stops.size()).isEqualTo(2);
        assertThat(stops.get(0).get("route_id").asText()).isEqualTo(stops.get(1).get("route_id").asText());
        assertThat(stops.get(0).get("order_id").asText()).isEqualTo(near.toString());
        assertThat(stops.get(1).get("order_id").asText()).isEqualTo(far.toString());
        var actor=new live.tomato.common.Actor(rider,"RIDER");
        for(UUID id:List.of(near,far)) {
            orders.change(actor,id,new live.tomato.order.OrderService.Change("PICKED_UP",null));
            orders.change(actor,id,new live.tomato.order.OrderService.Change("DELIVERED",null));
        }
        assertThat(http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),String.class).getBody()).isEqualTo("[]");
        assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isZero();
    }

    @Test void opposingDestinationsDoNotShareARoute() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER"), rider=fixtureRider(true,36);
        db.sql("insert into restaurants values(?,'Route',36,40,true)").param(shop).update();
        db.sql("update riders set capacity=2 where id=?").param(rider).update();
        for(double lat:List.of(36.008,35.992)) {
            UUID id=fixtureReady(shop,customer);
            db.sql("update orders set latitude=? where id=?").params(lat,id).update();
            dispatch.search(id);
            dispatch.decide(rider,(UUID)dispatch.pending(rider).getFirst().get("offer_id"),true);
        }
        assertThat(db.sql("select count(*) from assignments where rider_id=? and route_id is null")
            .param(rider).query(Integer.class).single()).isEqualTo(2);
    }

    @Test void surgeBreaksDistanceTiesByFreeSlotsAndKeepsNearestFirst() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Surge',-22,40,true)").param(shop).update();
        fixtureRider(true,-22.001);
        fixtureRider(true,-22.001);
        UUID spare=UUID.fromString(locations.nearby(-22,40).getLast());
        db.sql("update riders set capacity=2 where id=?").param(spare).update();
        UUID first=fixtureReady(shop,customer);
        for(int i=0;i<6;i++) fixtureReady(shop,customer);
        dispatch.search(first);
        assertThat(dispatch.pending(spare)).hasSize(1);
        assertThat(db.sql("select surge from dispatch_attempts where order_id=?").param(first).query(Boolean.class).single()).isTrue();
        UUID close=fixtureRider(true,-22);
        dispatch.search(fixtureReady(shop,customer));
        assertThat(dispatch.pending(close)).hasSize(1);
    }

    @Test void surgeShortensRetryOnlyWhenDemandExceedsSupply() {
        UUID shop=fixtureAccount("RESTAURANT"), customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Surge',-65,40,true)").param(shop).update();
        UUID first=fixtureReady(shop,customer);
        dispatch.search(first);
        assertThat(db.sql("select surge from dispatch_attempts where order_id=?").param(first).query(Boolean.class).single()).isFalse();
        UUID next=fixtureReady(shop,customer);
        dispatch.search(next);
        assertThat(db.sql("""
            select d.surge and b.due-d.at=interval '3 seconds' from dispatch_attempts d
            join outbox b on b.order_id=d.order_id where d.order_id=?
            """).param(next).query(Boolean.class).single()).isTrue();
    }

    @Test void openApiRetainsExistingOperationsAndRequiredHeaders() throws Exception {
        var document=http.getForObject("/v3/api-docs",tools.jackson.databind.JsonNode.class);
        assertThat(document.at("/servers/0/url").asText()).isEqualTo("/");
        java.nio.file.Files.writeString(java.nio.file.Path.of("target","openapi.json"),document.toString());
        var paths=document.path("paths");
        paths.forEach(path->path.forEach(operation->{
            assertThat(operation.path("description").asText()).as(operation.path("operationId").asText()).isNotBlank();
            operation.path("parameters").forEach(parameter->
                assertThat(parameter.path("description").asText()).as(parameter.path("name").asText()).isNotBlank());
        }));
        assertThat(paths.path("/api/auth/register").at("/post/description").asText())
            .contains("12–72","72 UTF-8 bytes","CUSTOMER","RESTAURANT","RIDER");
        assertThat(document.at("/components/schemas/Registration/properties/role/enum").valueStream()
            .map(v->v.asText()).toList()).containsExactly("CUSTOMER","RESTAURANT","RIDER");
        assertThat(paths.path("/api/auth/register").at("/post/responses/400/content/application~1json/example/message").asText())
            .contains("password","12","72");
        assertThat(document.at("/security/0").has("bearer")).isTrue();
        assertThat(document.at("/components/securitySchemes/webhookSignature/name").asText()).isEqualTo("X-Signature");
        for(String route:List.of("auth/register","auth/login","auth/refresh","eval/actors")) {
            var security=paths.path("/api/"+route).at("/post/security");
            assertThat(security.isArray() && security.isEmpty()).as(route).isTrue();
        }
        assertThat(paths.path("/api/payments/webhook").at("/post/security/0").has("webhookSignature")).isTrue();
        assertThat(paths.path("/api/payments/webhook").at("/post/description").asText())
            .contains("`t=<seconds>,v1=<hex digest>`");
        var demo=paths.path("/api/eval/actors").at("/post/requestBody/content/application~1json/example");
        for(String role:List.of("customers","restaurants","riders")) assertThat(demo.path(role).asInt()).isOne();
        assertThat(demo.path("rider_capacity").asInt()).isEqualTo(2);
        assertThat(paths.path("/api/orders").at("/post/description").asText()).contains("Idempotency-Key");
        assertThat(paths.path("/api/riders/{id}/location").at("/post/description").asText()).contains("timestamp");
        var webhook=paths.path("/api/payments/webhook").at("/post/requestBody/content")
            .path("application/json").path("schema");
        assertThat(webhook.path("type").asText()).isEqualTo("object");
        assertThat(webhook.path("required").valueStream().map(v->v.asText()).toList())
            .containsExactlyInAnyOrder("id","type","data");
        assertThat(webhook.at("/properties/type/enum").valueStream().map(v->v.asText()).toList())
            .containsExactlyInAnyOrder("payment.succeeded","payment.failed");
        var data=webhook.at("/properties/data");
        assertThat(data.path("required").valueStream().map(v->v.asText()).toList())
            .containsExactlyInAnyOrder("order_id","amount");
        assertThat(data.at("/properties/order_id/format").asText()).isEqualTo("uuid");
        assertThat(data.at("/properties/amount/type").asText()).isEqualTo("integer");
        assertThat(data.at("/properties/amount/format").asText()).isEqualTo("int64");
        assertThat(document.at("/components/schemas/ErrorBody/properties").size()).isEqualTo(5);
        var responses=paths.path("/api/me").at("/get/responses");
        assertThat(responses.at("/503/headers").has("Retry-After")).isTrue();
        assertThat(responses.at("/429/content").path("application/json").at("/schema/$ref").asText())
            .isEqualTo("#/components/schemas/ErrorBody");
        var operations=Map.of(
            "get",List.of("admin/orders/{id}/delay","admin/stats","admin/{resource}","me","me/addresses","notifications",
                "orders","orders/{id}","orders/{id}/track","restaurants","restaurants/{id}/menu",
                "riders/{id}/availability","riders/{id}/location","riders/{id}/offers","riders/{id}/route"),
            "post",List.of("auth/login","auth/logout","auth/refresh","auth/register","eval/actors","eval/report",
                "me/addresses","notifications/{id}/read","orders","orders/{id}/status","payments/webhook",
                "restaurants/me/menu","riders/{id}/location","riders/{id}/offers/{offerId}/accept",
                "riders/{id}/offers/{offerId}/reject","support/ask","admin/orders/{id}/close","admin/failed-jobs/{failureId}/retry"),
            "put",List.of("admin/users/{id}/enabled","me/addresses/{id}","restaurants/me","riders/{id}/availability"),
            "patch",List.of("me"),"delete",List.of("me/addresses/{id}"));
        assertThat(paths.valueStream().mapToInt(path->path.size()).sum()).isEqualTo(39);
        operations.forEach((method,routes)->routes.forEach(route->
            assertThat(paths.path("/api/"+route).path(method).path("responses").has("200")).as("%s %s",method,route).isTrue()));
        Map.of("orders","Idempotency-Key","payments/webhook","X-Signature").forEach((route,header)->{
            var parameters=paths.path("/api/"+route).path("post").path("parameters");
            boolean found=false;
            for(var parameter:parameters) {
                if(header.equals(parameter.path("name").asText()) && "header".equals(parameter.path("in").asText())
                        && parameter.path("required").asBoolean()) found=true;
            }
            assertThat(found).as(header).isTrue();
        });
        var stream=paths.path("/api/orders/{id}/track").at("/get/responses/200/content").path("text/event-stream");
        assertThat(stream.at("/schema/oneOf/0/$ref").asText()).isEqualTo("#/components/schemas/Snapshot");
        assertThat(stream.at("/schema/oneOf/1/properties/retry_seconds/type").asText()).isEqualTo("integer");
        var state=paths.path("/api/riders/{id}/availability").at("/get/responses/200/content").path("*/*");
        if(state.isMissingNode()) state=paths.path("/api/riders/{id}/availability").at("/get/responses/200/content").path("application/json");
        assertThat(state.at("/schema/$ref").asText()).isEqualTo("#/components/schemas/RiderState");
        var fields=document.at("/components/schemas/RiderState/properties");
        assertThat(fields.size()).isEqualTo(6);
        for(String name:List.of("available","online")) assertThat(fields.path(name).path("type").asText()).isEqualTo("boolean");
        for(String name:List.of("capacity","active","remaining","completed_deliveries"))
            assertThat(fields.path(name).path("type").asText()).isEqualTo("integer");
        assertThat(document.at("/components/schemas/Snapshot/properties").size()).isEqualTo(8);
        assertThat(document.at("/components/schemas/Snapshot/required").size()).isEqualTo(8);
        for(String field:List.of("rider_id","rider_location","rider_online","eta_minutes"))
            assertThat(document.at("/components/schemas/Snapshot/properties/"+field+"/anyOf/1/type").asText()).isEqualTo("null");
        assertThat(stream.at("/schema/oneOf/1/required/0").asText()).isEqualTo("retry_seconds");
    }

    HttpHeaders adminHeaders() {
        UUID id=fixtureAccount("ADMIN");
        String password=UUID.randomUUID().toString();
        db.sql("update accounts set password_hash=? where id=?").params(passwords.encode(password),id).update();
        var headers=new HttpHeaders();
        headers.setBearerAuth(auth.login(id+"@example.test",password).token());
        return headers;
    }
    @Autowired org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder passwords;

    @Test void adminStatsAndOperationalResourcesAreReadable() {
        var request=new HttpEntity<>(adminHeaders());
        var stats=http.exchange("/api/admin/stats",HttpMethod.GET,request,tools.jackson.databind.JsonNode.class);
        assertThat(stats.getStatusCode()).isEqualTo(HttpStatus.OK);
        for(String key:List.of("orders","assignments","expired","rejected","dispatch_backlog","capacity_violations"))
            assertThat(stats.getBody().path(key).isNumber()).as(key).isTrue();
        for(String resource:List.of("users","customers","restaurants","riders","orders","offers","pending-offers",
                "expired-offers","active-deliveries","completed-deliveries","payment-reviews","payments",
                "attempts","failed-jobs","deliveries","audit")) {
            var page=http.exchange("/api/admin/"+resource,HttpMethod.GET,request,tools.jackson.databind.JsonNode.class);
            assertThat(page.getStatusCode()).as(resource).isEqualTo(HttpStatus.OK);
            assertThat(page.getBody().isArray()).as(resource).isTrue();
        }
    }

    @Test void disableProtectsOpenWork() {
        var admin=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT"), rider=fixtureRider(true,-42);
        db.sql("insert into restaurants values(?,'Shop',-42,40,true)").param(shop).update();
        UUID id=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("update orders set status='ACCEPTED' where id=?").param(id).update();
        var disable=new HttpEntity<>(Map.of("enabled",false),admin);
        String path="/api/admin/users/{id}/enabled";
        assertThat(http.exchange(path,HttpMethod.PUT,disable,String.class,shop).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        orders.change(new live.tomato.common.Actor(shop,"RESTAURANT"),id,new live.tomato.order.OrderService.Change("READY",null));
        assertThat(http.exchange(path,HttpMethod.PUT,disable,String.class,shop).getStatusCode()).isEqualTo(HttpStatus.OK);
        dispatch.search(id);
        dispatch.decide(rider,(UUID)dispatch.pending(rider).getFirst().get("offer_id"),true);
        var actor=new live.tomato.common.Actor(rider,"RIDER");
        for(String next:List.of("PICKED_UP","DELIVERED")) {
            assertThat(http.exchange(path,HttpMethod.PUT,disable,String.class,rider).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(db.sql("select enabled from accounts where id=?").param(rider).query(Boolean.class).single()).isTrue();
            orders.change(actor,id,new live.tomato.order.OrderService.Change(next,null));
        }
        assertThat(http.exchange(path,HttpMethod.PUT,disable,String.class,rider).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isZero();
    }

    @Test void dispatchTimeoutCanBeRetriedOnce(@Autowired live.tomato.dispatch.DispatchQueue queue) throws Exception {
        var admin=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT"),customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Shop',-44,40,true)").param(shop).update();
        UUID id=fixtureReady(shop,customer);
        UUID previous=fixtureRider(true,-44);
        db.sql("insert into offers(id,order_id,rider_id,status) values(?,?,?,'EXPIRED')")
            .params(UUID.randomUUID(),id,previous).update();
        db.sql("insert into payments(order_id,status) values(?,'SUCCEEDED')").param(id).update();
        db.sql("update orders set updated_at=now()-interval '16 minutes' where id=?").param(id).update();
        dispatch.search(id);
        dispatch.search(id);
        dispatch.recoverStrandedOrders();
        assertThat(db.sql("select count(*) from outbox where order_id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("select reason from dispatch_attempts where order_id=?").param(id).query(String.class).list())
            .containsExactly("DISPATCH_TIMEOUT");
        long failure=db.sql("select id from failed_dispatch_jobs where order_id=?").param(id).query(Long.class).single();
        assertThat(http.exchange("/api/admin/orders/"+id+"/delay",HttpMethod.GET,new HttpEntity<>(admin),Map.class)
            .getBody()).containsEntry("category","DISPATCH_FAILURE");
        assertThat(db.sql("select count(*) from notifications where order_id=? and kind='DISPATCH_FAILURE'")
            .param(id).query(Integer.class).single()).isOne();
        String path="/api/admin/failed-jobs/"+failure+"/retry";
        var other=new HttpHeaders();
        other.setBearerAuth(auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER).token());
        assertThat(http.postForEntity(path,new HttpEntity<>(other),String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var start=new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<Integer> retry=()->{
                start.await();
                return http.postForEntity(path,new HttpEntity<>(admin),String.class).getStatusCode().value();
            };
            var first=pool.submit(retry);
            var second=pool.submit(retry);
            start.countDown();
            assertThat(List.of(first.get(),second.get())).containsExactlyInAnyOrder(200,409);
        }
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(()->
            db.sql("select count(*) from dispatch_attempts where order_id=? and reason='NO_ELIGIBLE_RIDER'").param(id).query(Integer.class).single()>0);
        db.sql("delete from outbox where order_id=?").param(id).update();
        queue.archiveFailure(id.toString());
        dispatch.expireDispatchWindows();
        assertThat(db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from dispatch_recoveries where order_id=?").param(id).query(Integer.class).single()).isOne();
        assertThat(dispatch.pending(previous)).isEmpty();
        UUID rider=fixtureRider(true,-44);
        dispatch.search(id);
        assertThat(dispatch.pending(rider)).hasSize(1);
    }

    @Test void operatorCanCloseAbandonedWorkOnceWithoutReportingDelivery() {
        var admin=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT"),customer=fixtureAccount("CUSTOMER"),rider=fixtureRider(true,-43);
        db.sql("insert into restaurants values(?,'Shop',-43,40,true)").param(shop).update();
        for(String stage:List.of("ACCEPTED","READY","PICKED_UP")) {
            UUID id=fixtureReady(shop,customer);
            db.sql("insert into payments(order_id,status) values(?,'SUCCEEDED')").param(id).update();
            boolean kitchen=stage.equals("ACCEPTED");
            if(kitchen) db.sql("update orders set status='ACCEPTED' where id=?").param(id).update();
            else {
                dispatch.search(id);
                dispatch.decide(rider,(UUID)dispatch.pending(rider).getFirst().get("offer_id"),true);
                if(stage.equals("PICKED_UP"))
                    orders.change(new live.tomato.common.Actor(rider,"RIDER"),id,new live.tomato.order.OrderService.Change(stage,null));
            }
            String path="/api/admin/orders/"+id+"/close";
            var body=Map.of("expected_status",stage,"responsible_id",kitchen?shop:rider,"reason","Operator confirmed abandonment");
            var wrong=new HttpHeaders();
            wrong.setBearerAuth(auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER).token());
            assertThat(http.postForEntity(path,new HttpEntity<>(body,wrong),String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            var stale=Map.of("expected_status","PLACED","responsible_id",shop,"reason","Stale decision");
            assertThat(http.postForEntity(path,new HttpEntity<>(stale,admin),String.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            var request=new HttpEntity<>(body,admin);
            assertThat(http.postForEntity(path,request,String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(http.postForEntity(path,request,String.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(orders.details(new live.tomato.common.Actor(customer,"CUSTOMER"),id))
                .containsEntry("status","CANCELLED").containsEntry("payment_status","SUCCEEDED");
            assertThat(db.sql("select active from riders where id=?").param(rider).query(Integer.class).single()).isZero();
            assertThat(db.sql("select count(*) from assignments where order_id=?").param(id).query(Integer.class).single()).isZero();
            for(var viewer:List.of(new live.tomato.common.Actor(customer,"CUSTOMER"),new live.tomato.common.Actor(shop,"RESTAURANT")))
                assertThat(orders.details(viewer,id).get("history").toString())
                    .contains("Closed by operations").doesNotContain("Operator confirmed abandonment");
            assertThat(db.sql("select reason from fulfilment_closures where order_id=?").param(id).query(String.class).single())
                .isEqualTo("Operator confirmed abandonment");
            assertThat(db.sql("select previous_status from fulfilment_closures where order_id=?").param(id).query(String.class).single()).isEqualTo(stage);
        }
    }

    @Test void archivedBrokerFailureRetriesThroughRabbit(@Autowired live.tomato.dispatch.DispatchQueue queue) {
        var admin=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT"),rider=fixtureRider(true,-45);
        db.sql("insert into restaurants values(?,'Shop',-45,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        queue.archiveFailure(order.toString());
        long failure=db.sql("select id from failed_dispatch_jobs where order_id=?").param(order).query(Long.class).single();
        var retry=http.postForEntity("/api/admin/failed-jobs/"+failure+"/retry",new HttpEntity<>(admin),String.class);
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.OK);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).until(()->!dispatch.pending(rider).isEmpty());
        queue.archiveFailure(order.toString());
        assertThat(dispatch.pending(rider)).hasSize(1);
        assertThat(db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(order).query(Integer.class).single()).isZero();
    }

    @Test void expiryRunsWhileRelayIsBlockedAndSupersedesItsClaim(
            @Autowired @Qualifier("relayScheduler") ThreadPoolTaskScheduler relay) throws Exception {
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        relay.execute(()->{
            started.countDown();
            try { release.await(15,TimeUnit.SECONDS); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try {
            assertThat(started.await(8,TimeUnit.SECONDS)).isTrue();
            UUID shop=fixtureAccount("RESTAURANT"),rider=fixtureRider(true,-53);
            db.sql("insert into restaurants values(?,'Shop',-53,40,true)").param(shop).update();
            UUID order=fixtureReady(shop,fixtureAccount("CUSTOMER")),claim=UUID.randomUUID();
            db.sql("insert into outbox(order_id,due,claim_id) values(?,now()+interval '30 seconds',?)")
                .params(order,claim).update();
            db.sql("insert into offers(id,order_id,rider_id,status,expires_at) values(?,?,?,'PENDING',now()-interval '1 second')")
                .params(UUID.randomUUID(),order,rider).update();
            await().atMost(Duration.ofSeconds(8)).until(()->db.sql("""
                select exists(select 1 from outbox where order_id=? and due<=now() and claim_id is null)
                """).param(order).query(Boolean.class).single());
            assertThat(db.sql("delete from outbox where claim_id=?").param(claim).update()).isZero();
            assertThat(db.sql("select reason from dispatch_attempts where order_id=?").param(order).query(String.class).list())
                .containsExactly("EXPIRED");
        } finally { release.countDown(); }
    }

    @Test void abandonedRelayClaimIsReclaimedOnce() {
        UUID shop=fixtureAccount("RESTAURANT"),rider=fixtureRider(true,-54);
        db.sql("insert into restaurants values(?,'Shop',-54,40,true)").param(shop).update();
        UUID order=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("insert into outbox(order_id,due,claim_id) values(?,now()-interval '1 second',?)")
            .params(order,UUID.randomUUID()).update();
        await().atMost(Duration.ofSeconds(15)).until(()->!dispatch.pending(rider).isEmpty());
        await().atMost(Duration.ofSeconds(5)).until(()->db.sql("select count(*) from outbox where order_id=?")
            .param(order).query(Integer.class).single()==0);
        assertThat(dispatch.pending(rider)).hasSize(1);
    }

    private void awaitBlockedReader(int backend) {
        await().atMost(Duration.ofSeconds(12)).until(()->db.sql("""
            select exists(select 1 from pg_stat_activity where ?=any(pg_blocking_pids(pid)))
            """).param(backend).query(Boolean.class).single());
    }

    @Test void detailsAndEtaUseOneSnapshotDuringCancellation(@Autowired DataSource source) throws Exception {
        var customer=auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER);
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Shop',-55,40,true)").param(shop).update();
        UUID id=fixtureReady(shop,customer.id());
        db.sql("update orders set status='PLACED' where id=?").param(id).update();
        db.sql("insert into order_history(order_id,status) values(?,'PLACED')").param(id).update();
        db.sql("insert into payments(order_id,status) values(?,'PENDING')").param(id).update();
        var headers=new HttpHeaders();
        headers.setBearerAuth(customer.token());
        String path="/api/orders/"+id;
        try(var pool=Executors.newVirtualThreadPerTaskExecutor();var gate=source.getConnection()) {
            gate.setAutoCommit(false);
            var statement=gate.createStatement();
            statement.execute("lock table order_items in access exclusive mode");
            var pid=statement.executeQuery("select pg_backend_pid()");
            pid.next();
            var read=pool.submit(()->http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class));
            try {
                awaitBlockedReader(pid.getInt(1));
                orders.change(new live.tomato.common.Actor(customer.id(),"CUSTOMER"),id,
                    new live.tomato.order.OrderService.Change("CANCELLED","Changed plans"));
            } finally { gate.rollback(); }
            var before=read.get(10,TimeUnit.SECONDS).getBody();
            assertThat(before.path("status").asText()).isEqualTo("PLACED");
            assertThat(before.path("history").size()).isOne();
            assertThat(before.path("eta_minutes").asInt()).isPositive();
            var after=http.exchange(path,HttpMethod.GET,new HttpEntity<>(headers),tools.jackson.databind.JsonNode.class).getBody();
            assertThat(after.path("status").asText()).isEqualTo("CANCELLED");
            assertThat(after.path("history").size()).isEqualTo(2);
            assertThat(after.path("eta_minutes").isNull()).isTrue();
        }
    }

    @Test void disablementSerializesWithLoginAndRefresh(@Autowired DataSource source) throws Exception {
        String password=UUID.randomUUID().toString(),email=UUID.randomUUID()+"@example.test";
        var user=auth.register(email,"Concurrency",password,live.tomato.auth.Account.Role.CUSTOMER);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor();var gate=source.getConnection()) {
            gate.setAutoCommit(false);
            var disable=gate.prepareStatement("update accounts set enabled=false where id=? returning pg_backend_pid()");
            disable.setObject(1,user.id());
            var pid=disable.executeQuery();
            pid.next();
            var login=pool.submit(()->auth.login(email,password));
            try {
                awaitBlockedReader(pid.getInt(1));
                var refresh=pool.submit(()->auth.refresh(user.refresh_token()));
                await().atMost(Duration.ofSeconds(8)).until(()->db.sql("""
                    select count(*) from pg_stat_activity where ?=any(pg_blocking_pids(pid))
                    """).param(pid.getInt(1)).query(Integer.class).single()>=2);
                var revoke=gate.prepareStatement("delete from sessions where account_id=?");
                revoke.setObject(1,user.id());
                revoke.executeUpdate();
                gate.commit();
                for(var attempt:List.of(login,refresh)) {
                    var error=org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                        ()->attempt.get(5,TimeUnit.SECONDS));
                    assertThat(error.getCause()).isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                        cause->assertThat(cause.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
                }
            } finally { gate.rollback(); }
        }
        assertThat(db.sql("select count(*) from sessions where account_id=?").param(user.id()).query(Integer.class).single()).isZero();
    }

    @Test void evaluationUsesCapacityAtAssignmentAcrossReportBoundaries() {
        UUID shop=fixtureAccount("RESTAURANT"),rider=fixtureRider(true,-58);
        db.sql("insert into restaurants values(?,'Shop',-58,40,true)").param(shop).update();
        db.sql("update riders set capacity=2 where id=?").param(rider).update();
        var customer=auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER);
        var ids=List.of(fixtureReady(shop,customer.id()),fixtureReady(shop,customer.id()));
        for(UUID id:ids) {
            dispatch.search(id);
            dispatch.decide(rider,(UUID)dispatch.pending(rider).getFirst().get("offer_id"),true);
        }
        assertThat(db.sql("select occupied from assignment_load where order_id=?").param(ids.getLast()).query(Integer.class).single()).isEqualTo(2);
        for(UUID id:ids) for(String next:List.of("PICKED_UP","DELIVERED"))
            orders.change(new live.tomato.common.Actor(rider,"RIDER"),id,new live.tomato.order.OrderService.Change(next,null));
        db.sql("update riders set capacity=1 where id=?").param(rider).update();
        var headers=new HttpHeaders();
        headers.setBearerAuth(customer.token());
        var result=http.postForObject("/api/eval/report",new HttpEntity<>(Map.of("orders",ids),headers),tools.jackson.databind.JsonNode.class);
        assertThat(result.path("capacity_violations").asInt(-1)).isZero();
    }

    @Test void evaluationBatchesIsolateReportsMenusCheckoutAndDispatch() {
        var spec=Map.of("riders",1,"customers",2,"restaurants",1,"rider_capacity",1,"near",Map.of("lat",62.0,"lng",40.0));
        var first=http.postForObject("/api/eval/actors",spec,tools.jackson.databind.JsonNode.class);
        var second=http.postForObject("/api/eval/actors",spec,tools.jackson.databind.JsonNode.class);
        var customer=first.at("/customers/0");
        var shop=first.at("/restaurants/0");
        var otherShop=second.at("/restaurants/0");
        var headers=new HttpHeaders();
        headers.setBearerAuth(customer.path("token").asText());
        var restaurants=http.exchange("/api/restaurants",HttpMethod.GET,new HttpEntity<>(headers),String.class);
        assertThat(restaurants.getBody()).contains(shop.path("id").asText()).doesNotContain(otherShop.path("id").asText());
        assertThat(http.exchange("/api/restaurants/"+otherShop.path("id").asText()+"/menu",HttpMethod.GET,
            new HttpEntity<>(headers),String.class).getBody()).isEqualTo("[]");
        var actor=new live.tomato.common.Actor(UUID.fromString(customer.path("id").asText()),"CUSTOMER");
        var cart=new live.tomato.order.OrderService.Create(UUID.fromString(otherShop.path("id").asText()),
            new live.tomato.common.Place("Test",62.0,40.0),
            List.of(new live.tomato.order.OrderService.Line(UUID.fromString(otherShop.path("item_id").asText()),1)));
        org.assertj.core.api.Assertions.assertThatThrownBy(()->orders.create(actor,"mixed",cart)).hasMessageContaining("409");
        UUID local=fixtureReady(UUID.fromString(shop.path("id").asText()),UUID.fromString(first.at("/customers/1/id").asText()));
        UUID foreign=fixtureReady(UUID.fromString(otherShop.path("id").asText()),UUID.fromString(second.at("/customers/0/id").asText()));
        assertThat(http.postForEntity("/api/eval/report",new HttpEntity<>(Map.of("orders",List.of(local)),headers),String.class)
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(http.postForEntity("/api/eval/report",new HttpEntity<>(Map.of("orders",List.of(local,foreign)),headers),String.class)
            .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UUID rider=UUID.fromString(first.at("/riders/0/id").asText());
        db.sql("update riders set available=false where id=?").param(rider).update();
        dispatch.search(local);
        assertThat(dispatch.pending(UUID.fromString(second.at("/riders/0/id").asText()))).isEmpty();
        assertThat(db.sql("select reason from dispatch_attempts where order_id=?").param(local).query(String.class).single())
            .isEqualTo("NO_ELIGIBLE_RIDER");
        var rotated=auth.refresh(customer.path("refresh_token").asText());
        assertThat(decoder.decode(rotated.token()).getSubject()).isEqualTo(actor.id().toString());
        db.sql("update accounts set created_at=now()-interval '49 hours' where id=?").param(actor.id()).update();
        org.assertj.core.api.Assertions.assertThatThrownBy(()->auth.refresh(rotated.refresh_token())).hasMessageContaining("401");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->decoder.decode(rotated.token()))
            .isInstanceOf(org.springframework.security.oauth2.jwt.JwtException.class);
    }

    @Test void webhookLimitCoversDeclaredAndChunkedBodies() throws Exception {
        var uri=java.net.URI.create(http.getRootUri()+"/api/payments/webhook");
        try(var client=java.net.http.HttpClient.newHttpClient()) {
            byte[] large=new byte[128*1024+1];
            for(var body:List.of(java.net.http.HttpRequest.BodyPublishers.ofByteArray(large),
                    java.net.http.HttpRequest.BodyPublishers.ofInputStream(()->new java.io.ByteArrayInputStream(large)))) {
                var req=java.net.http.HttpRequest.newBuilder(uri).header("X-Signature","invalid")
                    .header("Content-Type","application/json").POST(body).build();
                var res=client.send(req,java.net.http.HttpResponse.BodyHandlers.ofString());
                assertThat(res.statusCode()).isEqualTo(413);
                assertThat(res.body()).contains("128 KiB","/api/payments/webhook");
            }
        }
    }

    @Test void replayFingerprintsKeepLegacyRetriesAndHideRawData(@Autowired tools.jackson.databind.ObjectMapper json) throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"),item=UUID.randomUUID();
        db.sql("insert into restaurants values(?,'Shop',63,40,true)").param(shop).update();
        db.sql("insert into menu_items values(?,?,'Meal',234)").params(item,shop).update();
        var actor=new live.tomato.common.Actor(fixtureAccount("CUSTOMER"),"CUSTOMER");
        var cart=new live.tomato.order.OrderService.Create(shop,new live.tomato.common.Place("Private destination",63.0,40.0),
            List.of(new live.tomato.order.OrderService.Line(item,1)));
        var placed=orders.create(actor,"privacy",cart);
        assertThat(db.sql("select payload from order_keys where order_id=?").param(placed.id()).query(String.class).single())
            .doesNotContain("Private destination").hasSize(66);
        db.sql("update order_keys set payload=? where order_id=?").params(json.writeValueAsString(cart),placed.id()).update();
        assertThat(orders.create(actor,"privacy",cart)).isEqualTo(placed);
        String event=json.writeValueAsString(Map.of("id",UUID.randomUUID(),"type","payment.succeeded",
            "data",Map.of("order_id",placed.id(),"amount",placed.total(),"memo","Private memo")));
        var headers=new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Signature",signature(event));
        assertThat(http.postForEntity("/api/payments/webhook",new HttpEntity<>(event.getBytes(),headers),String.class)
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(db.sql("select payload::text from webhook_events where order_id=?").param(placed.id()).query(String.class).single())
            .doesNotContain("Private memo").hasSize(66);
        String changed=event.replace("Private memo","Other memo");
        org.assertj.core.api.Assertions.assertThatThrownBy(()->payments.receive(signature(changed),changed.getBytes())).hasMessageContaining("409");
        db.sql("update webhook_events set payload=?::jsonb where order_id=?").params(event,placed.id()).update();
        payments.receive(signature(event),event.getBytes());
    }

    @Test void inactiveGeoRegionsAreSweptWithoutRemovingFreshPositions(@Autowired org.springframework.data.redis.core.StringRedisTemplate cache) {
        UUID stale=fixtureRider(true,67),fresh=fixtureRider(true,67);
        cache.delete("location:"+stale);
        locations.sweepStaleLocations();
        assertThat(cache.opsForZSet().score("tomato:riders",stale.toString())).isNull();
        assertThat(cache.opsForZSet().score("tomato:riders",fresh.toString())).isNotNull();
    }

    @Test void loginRejectsOverlongUtf8Password() {
        var login=Map.of("email","example@example.test","password","é".repeat(37));
        assertThat(http.postForEntity("/api/auth/login",login,String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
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

    @Test void overdueClaimCanBeClosedBeforeLateDelivery(@Autowired live.tomato.dispatch.DispatchQueue queue) {
        var headers=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Shop',-61,40,true)").param(shop).update();
        UUID id=fixtureReady(shop,fixtureAccount("CUSTOMER"));
        db.sql("insert into payments(order_id,status) values(?,'SUCCEEDED')").param(id).update();
        db.sql("insert into outbox(order_id,due,claim_id) values(?,now()+interval '1 minute',gen_random_uuid())").param(id).update();
        db.sql("update orders set updated_at=now()-interval '20 minutes' where id=?").param(id).update();
        dispatch.expireDispatchWindows();
        var body=Map.of("expected_status","READY","responsible_id",shop,"reason","Internal incident");
        assertThat(http.postForEntity("/api/admin/orders/"+id+"/close",new HttpEntity<>(body,headers),String.class)
            .getStatusCode()).isEqualTo(HttpStatus.OK);
        fixtureRider(true,-61);
        queue.receive(id.toString());
        queue.archiveFailure(id.toString());
        assertThat(db.sql("select count(*) from offers where order_id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from failed_dispatch_jobs where order_id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from notifications where order_id=? and kind='DISPATCH_FAILURE'")
            .param(id).query(Integer.class).single()).isOne();
    }

    @Test void paidCancellationsAreReconciledOnceInEitherOrder() throws Exception {
        UUID shop=fixtureAccount("RESTAURANT"),customer=fixtureAccount("CUSTOMER");
        db.sql("insert into restaurants values(?,'Shop',-60,40,true)").param(shop).update();
        for(boolean late:List.of(true,false)) {
            UUID order=fixtureReady(shop,customer);
            db.sql("update orders set status='PLACED' where id=?").param(order).update();
            db.sql("insert into payments(order_id,status) values(?,'PENDING')").param(order).update();
            String event="""
                {"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":105}}
                """.formatted(UUID.randomUUID(),order);
            if(!late) payments.receive(signature(event),event.getBytes());
            orders.change(new live.tomato.common.Actor(customer,"CUSTOMER"),order,
                new live.tomato.order.OrderService.Change("CANCELLED","Changed mind"));
            payments.receive(signature(event),event.getBytes());
            payments.receive(signature(event),event.getBytes());
            assertThat(db.sql("select total from payment_reviews where order_id=?").param(order).query(Long.class).list())
                .containsExactly(105L);
        }
    }

    @Test void retirementIsExplicitScopedAndRejectsLiveAccounts() {
        UUID run=UUID.randomUUID();
        var customer=auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER,run);
        var shop=auth.createEvaluationSession(live.tomato.auth.Account.Role.RESTAURANT,run);
        var other=auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER);
        db.sql("insert into restaurants values(?,'Shop',-59,40,true)").param(shop.id()).update();
        UUID id=fixtureReady(shop.id(),customer.id());
        org.assertj.core.api.Assertions.assertThatThrownBy(()->db.sql("select retire_evaluation(?)")
            .param(run).query(Integer.class).single()).hasStackTraceContaining("Evaluation is active");
        db.sql("update accounts set created_at=now()-interval '49 hours' where evaluation_run=?").param(run).update();
        db.sql("update sessions set expires_at=now()-interval '1 hour' where account_id in (?,?)")
            .params(customer.id(),shop.id()).update();
        assertThat(db.sql("select retire_evaluation(?)").param(run).query(Integer.class).single()).isEqualTo(2);
        assertThat(db.sql("select retire_evaluation(?)").param(run).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from orders where id=?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("select count(*) from sessions where account_id=?").param(other.id()).query(Integer.class).single()).isOne();
    }

    @Test void revokedStreamsCloseBeforeAnotherPaymentFrame() throws Exception {
        var admin=adminHeaders();
        UUID shop=fixtureAccount("RESTAURANT");
        db.sql("insert into restaurants values(?,'Shop',-58,40,true)").param(shop).update();
        for(String action:List.of("logout","disable","refresh")) {
            var customer=auth.createEvaluationSession(live.tomato.auth.Account.Role.CUSTOMER);
            UUID id=fixtureReady(shop,customer.id());
            db.sql("insert into payments(order_id,status) values(?,'PENDING')").param(id).update();
            var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create(http.getRootUri()+"/api/orders/"+id+"/track"))
                .header("Authorization","Bearer "+customer.token()).build();
            try(var client=java.net.http.HttpClient.newHttpClient();
                var stream=client.send(request,java.net.http.HttpResponse.BodyHandlers.ofInputStream()).body();
                var reader=new java.io.BufferedReader(new java.io.InputStreamReader(stream))) {
                assertThat(reader.readLine()).isEqualTo("event: snapshot");
                assertThat(reader.readLine()).contains("PENDING");
                assertThat(reader.readLine()).isEmpty();
                if(action.equals("logout")) {
                    var headers=new HttpHeaders();
                    headers.setBearerAuth(customer.token());
                    assertThat(http.postForEntity("/api/auth/logout",new HttpEntity<>(headers),String.class).getStatusCode())
                        .isEqualTo(HttpStatus.OK);
                } else if(action.equals("disable")) {
                    assertThat(http.exchange("/api/admin/users/"+customer.id()+"/enabled",HttpMethod.PUT,
                        new HttpEntity<>(Map.of("enabled",false),admin),String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
                } else auth.refresh(customer.refresh_token());
                db.sql("update payments set status='SUCCEEDED' where order_id=?").param(id).update();
                var next=java.util.concurrent.CompletableFuture.supplyAsync(()->reader.lines().findFirst());
                assertThat(next.get(8,TimeUnit.SECONDS)).as(action).isEmpty();
            }
        }
    }
}
