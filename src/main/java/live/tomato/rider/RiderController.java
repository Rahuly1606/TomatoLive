package live.tomato.rider;
import java.util.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import live.tomato.common.Actor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/riders/{id}")
class RiderController {
    record Availability(Boolean available,@Min(1) @Max(10) int capacity) {}
    final JdbcClient db;
    final Locations locations;
    RiderController(JdbcClient db,Locations locations) { this.db=db; this.locations=locations; }
    static void check(Jwt jwt,UUID id) { Actor a=Actor.from(jwt); a.require("RIDER"); a.self(id); }
    @GetMapping("/route")
    List<Map<String,Object>> route(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        check(jwt,id);
        return db.sql("""
            select a.route_id,a.drop_sequence,a.order_id,o.status,o.pickup_lat,o.pickup_lng,o.latitude,o.longitude
            from assignments a join orders o on o.id=a.order_id
            where a.rider_id=? and a.completed_at is null and a.route_id is not null
            order by a.route_id,a.drop_sequence
            """).param(id).query().listOfRows();
    }
    record RiderState(boolean available,int capacity,int active,int remaining,long completed_deliveries,boolean online) {}
    @GetMapping("/availability") RiderState availability(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        check(jwt,id);
        var state=new LinkedHashMap<>(db.sql("""
            select available,capacity,active,capacity-active as remaining,
            (select count(*) from assignments where rider_id=r.id and completed_at is not null) completed_deliveries
            from riders r where id=?
            """).param(id).query().listOfRows().stream().findFirst()
            .orElse(Map.of("available",false,"capacity",0,"active",0,"remaining",0,"completed_deliveries",0L)));
        boolean available=(boolean)state.get("available");
        return new RiderState(available,(int)state.get("capacity"),(int)state.get("active"),
            (int)state.get("remaining"),(long)state.get("completed_deliveries"),available && locations.latest(id).isPresent());
    }
    @PutMapping("/availability") void available(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@Valid @RequestBody Availability body) {
        check(jwt,id);
        db.sql("""
            insert into riders(id,available,capacity) values(:id,coalesce(:available,false),:capacity)
            on conflict(id) do update set available=coalesce(:available,riders.available),capacity=excluded.capacity
            """).param("id",id).param("available",body.available).param("capacity",body.capacity).update();
    }
    @PostMapping("/location") void ping(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@Valid @RequestBody Locations.Ping ping) {
        check(jwt,id); locations.update(id,ping);
    }
    @GetMapping("/location") Optional<Locations.Ping> location(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        check(jwt,id); return locations.latest(id);
    }
}
