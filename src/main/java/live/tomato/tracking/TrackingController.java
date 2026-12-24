package live.tomato.tracking;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.context.request.async.*;
import org.springframework.web.context.request.NativeWebRequest;
import live.tomato.common.Actor;
import tools.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;

@RestController
class TrackingController {
    final TrackingService tracking;
    private final StreamBatch<UUID,UUID> sessions;
    final ObjectMapper json;
    final Semaphore slots=new Semaphore(2000);
    private final StreamSamples samples;

    TrackingController(TrackingService tracking, JdbcClient db, ObjectMapper json) {
        this.tracking = tracking;
        this.samples = new StreamSamples(tracking,System::nanoTime);
        this.sessions=new StreamBatch<>(ids->{
            var owners=new HashMap<UUID,UUID>();
            db.sql("""
                select s.id,s.account_id from sessions s join accounts a on a.id=s.account_id
                where s.id in (:ids) and a.enabled and a.role='CUSTOMER' and s.expires_at>statement_timestamp()
                  and (a.evaluation_run is null or a.created_at+interval '48 hours'>statement_timestamp())
                """).param("ids",ids).query().listOfRows()
                .forEach(row->owners.put((UUID)row.get("id"),(UUID)row.get("account_id")));
            return owners;
        });
        this.json = json;
    }

    @GetMapping(value="/api/orders/{id}/track",produces="text/event-stream")
    ResponseEntity<StreamingResponseBody> stream(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,
            jakarta.servlet.http.HttpServletRequest request,jakarta.servlet.http.HttpServletResponse response) {
        Actor actor=Actor.from(jwt);
        actor.require("CUSTOMER");
        if(!slots.tryAcquire()) return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(out->event(response,out,"retry_later",Map.of("retry_seconds",5)));
        var released=new AtomicBoolean();
        Runnable release=()->{ if(released.compareAndSet(false,true)) slots.release(); };
        TrackingService.Snapshot first;
        try {
            first=tracking.snapshot(actor,id);
            WebAsyncUtils.getAsyncManager(request).registerCallableInterceptor(this,new CallableProcessingInterceptor() {
                @Override public <T> void afterCompletion(NativeWebRequest req,java.util.concurrent.Callable<T> task) {
                    release.run();
                }
            });
        } catch(RuntimeException failure) {
            release.run();
            throw failure;
        }
        StreamingResponseBody body=out->{
            try(var sample=samples.subscribe(actor,id)) {
                TrackingService.Snapshot previous=null;
                for(int tick=0;tick<60 && java.time.Instant.now().isBefore(jwt.getExpiresAt());tick++) {
                    var current=tick==0?first:sample.read();
                    // Validate after potentially slow reads and before emitting this tick.
                    if(!actor.id().equals(sessions.read(UUID.fromString(jwt.getClaimAsString("sid"))))
                            || !java.time.Instant.now().isBefore(jwt.getExpiresAt())) return;
                    for(String type:changes(previous,current)) event(response,out,type,current);
                    if(current.status().equals("DELIVERED")) { event(response,out,"delivery_completed",current); return; }
                    if(current.status().equals("CANCELLED")) return;
                    if (tick % 5 == 4) {
                        out.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        response.flushBuffer();
                    }
                    previous=current;
                    if(tick<59) Thread.sleep(2000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally { release.run(); }
        };
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering","no").body(body);
    }
    static List<String> changes(TrackingService.Snapshot previous,TrackingService.Snapshot current) {
        if(previous==null) return List.of("snapshot");
        if(previous.equals(current)) return List.of();
        var types=new ArrayList<String>(4);
        if(!previous.status().equals(current.status())) types.add("order_status");
        if(!Objects.equals(previous.rider_id(),current.rider_id())) types.add("rider_assigned");
        if(!Objects.equals(previous.rider_location(),current.rider_location())) types.add("rider_location");
        if(!Objects.equals(previous.eta_minutes(),current.eta_minutes())) types.add("eta_updated");
        // Existing events carry the whole snapshot. Payment, availability or delay
        // can also change independently of all four event-specific fields.
        return types.isEmpty()?List.of("snapshot"):types;
    }

    private void event(jakarta.servlet.http.HttpServletResponse response,OutputStream out,String type,Object payload) throws IOException {
        out.write(("event: "+type+"\ndata: "+json.writeValueAsString(payload)+"\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        response.flushBuffer();
    }
}
