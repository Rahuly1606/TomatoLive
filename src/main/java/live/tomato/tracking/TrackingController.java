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
    final JdbcClient db;
    final ObjectMapper json;
    final Semaphore slots=new Semaphore(2000);
    private final StreamSamples samples;

    TrackingController(TrackingService tracking, JdbcClient db, ObjectMapper json) {
        this.tracking = tracking;
        this.samples = new StreamSamples(tracking,System::nanoTime);
        this.db = db;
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
                    if(tick%5==0 && !db.sql("select exists(select 1 from sessions s join accounts a on a.id=s.account_id where s.id=? and a.enabled and s.expires_at>now())")
                        .param(UUID.fromString(jwt.getClaimAsString("sid"))).query(Boolean.class).single()) return;
                    var current=tick==0?first:sample.read();
                    if(previous==null) event(response,out,"snapshot",current);
                    else {
                        if(!previous.status().equals(current.status())) event(response,out,"order_status",current);
                        if(!Objects.equals(previous.rider_id(),current.rider_id())) event(response,out,"rider_assigned",current);
                        if(!Objects.equals(previous.rider_location(),current.rider_location())) event(response,out,"rider_location",current);
                        if(!Objects.equals(previous.eta_minutes(),current.eta_minutes())) event(response,out,"eta_updated",current);
                    }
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
    private void event(jakarta.servlet.http.HttpServletResponse response,OutputStream out,String type,Object payload) throws IOException {
        out.write(("event: "+type+"\ndata: "+json.writeValueAsString(payload)+"\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        response.flushBuffer();
    }
}
