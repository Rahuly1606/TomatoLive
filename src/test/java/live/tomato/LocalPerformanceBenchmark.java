package live.tomato;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import live.tomato.dispatch.DispatchService;
import live.tomato.order.OrderService;
import live.tomato.common.Actor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.assertj.core.api.Assertions.assertThat;

// Opt in with -Dtest=LocalPerformanceBenchmark. All services and identities are disposable.
@Testcontainers
// Close scheduling and broker listeners before Testcontainers tears down their dependencies.
@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@org.springframework.test.context.ActiveProfiles("test")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class LocalPerformanceBenchmark {
    @Container static PostgreSQLContainer<?> pg=new PostgreSQLContainer<>("postgres:16-alpine")
        .withCommand("postgres","-c","shared_preload_libraries=pg_stat_statements");
    @Container static GenericContainer<?> cache=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static RabbitMQContainer broker=new RabbitMQContainer("rabbitmq:3.13-management-alpine");
    static final String secret=Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes());
    @DynamicPropertySource static void settings(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url",pg::getJdbcUrl);
        p.add("spring.datasource.username",pg::getUsername);
        p.add("spring.datasource.password",pg::getPassword);
        p.add("spring.rabbitmq.addresses",broker::getAmqpUrl);
        p.add("spring.data.redis.url",()->"redis://"+cache.getHost()+":"+cache.getMappedPort(6379));
        p.add("tomato.jwt-secret",()->secret);
        p.add("tomato.webhook-secret",()->secret);
        p.add("tomato.eval-enabled",()->"true");
        p.add("tomato.bootstrap-admin",()->"false");
        p.add("GROQ_API_KEY",()->"");
        p.add("OPENAI_API_KEY",()->"");
    }
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired StringRedisTemplate redis;
    @Autowired DispatchService dispatch;
    @Autowired OrderService orders;

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="dispatch.trials",matches="true")
    void fiveDispatchTrials() throws Exception {
        var folder=Files.createTempDirectory(Files.createDirectories(Path.of("target","measurements")),"trials-");
        var script=Path.of("simulator","run.py").toAbsolutePath();
        var failed=new ArrayList<Integer>();
        for(int trial=1;trial<=5;trial++) {
            var since=db.sql("select clock_timestamp()").query(java.time.OffsetDateTime.class).single();
            var command=new ProcessBuilder("python","-B","-u",script.toString(),"--url","http://127.0.0.1:"+port,
                "--keep-alive","--riders","100","--restaurants","10","--customers","100","--daily-target","21600",
                "--average-seconds","4","--peak-multiplier","10","--peak-seconds","120","--peak-issue-seconds","90",
                "--order-workers","48","--wait-for-offers","--timeout","90");
            command.environment().put("PAYMENT_WEBHOOK_SECRET",secret);
            try {
                run(command,folder,"trial-"+trial);
            } catch(AssertionError failure) {
                failed.add(trial);
            }
            // Each run has exactly one warm-up order before its measured peak.
            var counts=db.sql("""
                with peak as (select id,status from orders where created_at>=? order by created_at,id offset 1)
                select count(*) created,count(a.order_id) assigned,count(distinct a.rider_id) riders,
                    count(*) filter(where p.status='DELIVERED' and a.completed_at is not null) delivered,
                    count(f.order_id) failures,count(b.order_id) backlog
                from peak p left join assignments a on a.order_id=p.id
                left join failed_dispatch_jobs f on f.order_id=p.id left join outbox b on b.order_id=p.id
                """).param(since).query().singleRow();
            System.out.println("TRIAL "+trial+" "+counts);
            Files.writeString(folder.resolve("database-"+trial+".json"),new tools.jackson.databind.ObjectMapper().writeValueAsString(counts));
            if(!counts.get("created").equals(300L) || !counts.get("assigned").equals(300L)
                    || !counts.get("delivered").equals(300L) || !counts.get("failures").equals(0L)
                    || !counts.get("backlog").equals(0L)) failed.add(trial);
        }
        assertThat(failed).as("Failed dispatch trials").isEmpty();
    }

    @Test void localWorkloads() throws Exception {
        db.sql("create extension if not exists pg_stat_statements").update();
        var folder=Files.createDirectories(Path.of("target","measurements"));
        var root=Path.of("simulator").toAbsolutePath();
        var streams=new ProcessBuilder("node",root.resolve("streams.mjs").toString(),"1000","--distinct");
        streams.environment().put("TOMATO_STREAM_PORT",String.valueOf(port));
        run(streams,folder,"streams");
        var reads=db.sql("""
            select coalesce(sum(calls) filter(where query like 'select o.id,o.customer_id,o.status,o.pickup_lat,%'),0)::bigint snapshots,
                   coalesce(sum(calls) filter(where query like 'select s.id,s.account_id from sessions%'),0)::bigint sessions
            from pg_stat_statements
            """).query().singleRow();
        System.out.println("BENCH tracking_queries="+reads);
        assertThat((long)reads.get("snapshots")).isGreaterThan(1000L);
        assertThat((long)reads.get("sessions")).isPositive();

        var paced=new ProcessBuilder("python","-B",root.resolve("run.py").toString(),"--url","http://127.0.0.1:"+port,
            "--keep-alive","--riders","20","--restaurants","4","--customers","20","--daily-target","17280",
            "--average-seconds","5","--peak-multiplier","10","--peak-seconds","30","--wait-for-offers",
            "--parallel-replay","--timeout","90");
        paced.environment().put("PAYMENT_WEBHOOK_SECRET",secret);
        run(paced,folder,"paced");
        denseDispatch();
    }

    private void run(ProcessBuilder builder,Path folder,String label) throws Exception {
        var process=builder.directory(folder.toFile()).redirectErrorStream(true)
            .redirectOutput(folder.resolve(label+".log").toFile()).start();
        try {
            assertThat(process.waitFor(300,TimeUnit.SECONDS)).as(label).isTrue();
            assertThat(process.exitValue()).as(label).isZero();
        } finally { if(process.isAlive()) process.destroyForcibly(); }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="dense.only",matches="true")
    void denseOnly() { denseDispatch(); }

    private void denseDispatch() {
        UUID shop=UUID.randomUUID(),customer=UUID.randomUUID();
        db.sql("""
            insert into accounts(id,email,name,password_hash,role)
            values(?,'shop@example.invalid','Benchmark','disabled','RESTAURANT'),
                  (?,'customer@example.invalid','Benchmark','disabled','CUSTOMER')
            """).params(shop,customer).update();
        db.sql("insert into restaurants values(?,'Benchmark',45,40,true)").param(shop).update();
        db.sql("""
            with people as (
              insert into accounts(id,email,name,password_hash,role)
              select gen_random_uuid(),i||'@example.invalid','Fixture','disabled','RIDER'
              from generate_series(1,1000) i returning id
            ) insert into riders(id,available,capacity) select id,true,10 from people
            """).update();
        db.sql("""
            insert into accounts(id,email,name,password_hash,role)
            select gen_random_uuid(),'c'||i||'@example.invalid','Other','disabled','CUSTOMER'
            from generate_series(1,1000) i
            """).update();
        db.sql("""
            insert into orders(id,restaurant_id,customer_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
            select gen_random_uuid(),?,id,'Fixture',45,40,45,40,100,5,0,105,'DELIVERED'
            from accounts cross join generate_series(1,30) where name='Other'
            """).param(shop).update();
        for(String table:List.of("accounts","riders","orders","offers","assignments")) db.sql("analyze "+table).update();
        var ids=db.sql("select id from accounts where name='Fixture' order by id").query(UUID.class).list();
        redis.execute(new DefaultRedisScript<>("""
            for i,id in ipairs(ARGV) do
                redis.call('GEOADD',KEYS[1],40,45+i/100000,id)
                redis.call('HSET','location:'..id,'time',1,'latitude',45,'longitude',40)
                redis.call('EXPIRE','location:'..id,60)
            end
            return #ARGV
            """,Long.class),List.of("tomato:riders"),ids.stream().map(UUID::toString).toArray());
        var owner=new Actor(customer,"CUSTOMER");
        long[] search=new long[100],list=new long[100];
        for(int i=-20;i<100;i++) {
            UUID order=UUID.randomUUID();
            db.sql("""
                insert into orders(id,restaurant_id,customer_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
                values(?,?,?,'Fixture',45,40,45,40,100,5,0,105,'READY')
                """).params(order,shop,customer).update();
            long start=System.nanoTime();
            dispatch.search(order);
            long middle=System.nanoTime();
            var result=orders.list(owner,0,"");
            long end=System.nanoTime();
            assertThat(result).hasSize(Math.min(100,i+21));
            if(i>=0) { search[i]=middle-start; list[i]=end-middle; }
        }
        assertThat(db.sql("select count(*) from offers f join orders o on o.id=f.order_id where o.restaurant_id=? and f.status='PENDING'")
            .param(shop).query(Integer.class).single()).isEqualTo(120);
        // Force the exhaustive path. Earlier orders already have pending offers.
        db.sql("update riders set available=false where id in (select id from accounts where name='Fixture')").update();
        long[] offline=new long[30];
        for(int i=0;i<offline.length;i++) {
            UUID order=UUID.randomUUID();
            db.sql("""
                insert into orders(id,restaurant_id,customer_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
                values(?,?,?,'Fixture',45,40,45,40,100,5,0,105,'READY')
                """).params(order,shop,customer).update();
            long start=System.nanoTime();
            dispatch.search(order);
            offline[i]=System.nanoTime()-start;
            assertThat(db.sql("select reason from dispatch_attempts where order_id=? order by id limit 1")
                .param(order).query(String.class).single()).isEqualTo("NO_ELIGIBLE_RIDER");
        }
        Arrays.sort(offline);
        System.out.printf(Locale.ROOT,"BENCH unavailable_ms p50=%.3f p95=%.3f%n",offline[14]/1e6,offline[28]/1e6);
        Arrays.sort(search);
        Arrays.sort(list);
        System.out.printf(Locale.ROOT,"BENCH dispatch_ms p50=%.3f p95=%.3f list_ms p50=%.3f p95=%.3f%n",
            search[49]/1e6,search[94]/1e6,list[49]/1e6,list[94]/1e6);
    }
}
