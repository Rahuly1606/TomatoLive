package live.tomato.restaurant;
import java.util.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import live.tomato.common.Actor;
import live.tomato.common.Place;

@RestController
@RequestMapping("/api")
public class CatalogController {
    private final JdbcClient db;
    CatalogController(JdbcClient db) { this.db=db; }
    record Restaurant(@Valid @NotNull Place place,Boolean available) {}
    record Item(@NotBlank @Size(max=100) String name,@Min(1) @Max(10000000) long price) {}
    @PutMapping("/restaurants/me") void restaurant(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Restaurant r) {
        Actor a=Actor.from(jwt); a.require("RESTAURANT");
        db.sql("""
            insert into restaurants(id,address,latitude,longitude,available)
            values(:id,:address,:lat,:lng,coalesce(:available,false))
            on conflict(id) do update set address=excluded.address,latitude=excluded.latitude,
                longitude=excluded.longitude,available=coalesce(:available,restaurants.available)
            """).param("id",a.id()).param("address",r.place.address()).param("lat",r.place.latitude())
            .param("lng",r.place.longitude()).param("available",r.available).update();
    }
    @PostMapping("/restaurants/me/menu") UUID menuItem(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Item i) {
        Actor a=Actor.from(jwt); a.require("RESTAURANT");
        UUID id=UUID.randomUUID();
        db.sql("insert into menu_items values(?,?,?,?)").params(id,a.id(),i.name,i.price).update();
        return id;
    }
    @GetMapping("/restaurants") List<Map<String,Object>> restaurants(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="0") int page) {
        return db.sql("""
            select r.*,a.name from restaurants r join accounts a using(id) where r.available and a.enabled
            and a.evaluation_run is not distinct from (select evaluation_run from accounts where id=?)
            order by r.id limit 100 offset ?
            """).params(Actor.from(jwt).id(),Math.max(0L,page)*100).query().listOfRows();
    }
    @GetMapping("/restaurants/{id}/menu") List<Map<String,Object>> menu(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@RequestParam(defaultValue="0") int page) {
        return db.sql("""
            select m.id,m.name,m.price from menu_items m join accounts a on a.id=m.restaurant_id
            where m.restaurant_id=? and a.evaluation_run is not distinct from (select evaluation_run from accounts where id=?)
            order by m.id limit 100 offset ?
            """).params(id,Actor.from(jwt).id(),Math.max(0L,page)*100).query().listOfRows();
    }
    @PostMapping("/me/addresses") UUID address(@AuthenticationPrincipal Jwt jwt,@Valid @RequestBody Place p) {
        Actor a=Actor.from(jwt); a.require("CUSTOMER");
        UUID id=UUID.randomUUID();
        db.sql("insert into addresses values(?,?,?,?,?)").params(id,a.id(),p.address(),p.latitude(),p.longitude()).update();
        return id;
    }
    @PutMapping("/me/addresses/{id}") void updateAddress(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@Valid @RequestBody Place p) {
        if(db.sql("update addresses set address=?,latitude=?,longitude=? where id=? and customer_id=?")
            .params(p.address(),p.latitude(),p.longitude(),id,Actor.from(jwt).id()).update()==0)
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND,"Unknown address");
    }
    @GetMapping("/me/addresses") List<Map<String,Object>> addresses(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="0") int page) {
        return db.sql("select id,address,latitude,longitude from addresses where customer_id=? order by id limit 100 offset ?")
            .params(Actor.from(jwt).id(),Math.max(0L,page)*100).query().listOfRows();
    }
    @DeleteMapping("/me/addresses/{id}") void delete(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        db.sql("delete from addresses where id=? and customer_id=?").params(id,Actor.from(jwt).id()).update();
    }
}
