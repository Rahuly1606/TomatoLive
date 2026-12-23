package live.tomato.order;
import java.util.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import live.tomato.common.Actor;
import live.tomato.restaurant.CatalogController.Place;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;
import tools.jackson.databind.ObjectMapper;

@Service
public class OrderService {
    final JdbcClient db;
    final ObjectMapper json;
    OrderService(JdbcClient db,ObjectMapper json) { this.db=db; this.json=json; }
    public record Line(@NotNull UUID item_id,@Min(1) @Max(100) int quantity) {}
    public record Create(@NotNull UUID restaurant_id,@NotNull @Valid Place destination,@NotEmpty @Size(max=100) List<@NotNull @Valid Line> items) {}
    public record Created(UUID id,String status,long total) {}
    public record Change(@NotBlank String status,@Size(max=500) String reason) {}
    record Priced(UUID id,String name,long price,int quantity) {}
    @Transactional
    public Created create(Actor a,String key,Create request) {
        a.require("CUSTOMER");
        if(!key.matches("[A-Za-z0-9._:-]{1,128}")) throw new ResponseStatusException(BAD_REQUEST,"Invalid idempotency key");
        UUID id=UUID.randomUUID();
        String payload=json.valueToTree(request).toString();
        int inserted=db.sql("insert into order_keys values(?,?,?,?) on conflict do nothing").params(a.id(),key,payload,id).update();
        if(inserted==0) {
            return db.sql("""
                select o.id,'PLACED' as status,o.total from orders o join order_keys k on k.order_id=o.id
                where k.customer_id=? and k.request_key=? and cast(k.payload as jsonb)=cast(? as jsonb)
                """).params(a.id(),key,payload).query(Created.class).optional()
                .orElseThrow(()->new ResponseStatusException(CONFLICT,"Key already used with different order data"));
        }
        var restaurant=db.sql("select latitude,longitude from restaurants join accounts using(id) where id=? and available and enabled")
            .param(request.restaurant_id).query().listOfRows().stream().findFirst().orElseThrow(()->new ResponseStatusException(CONFLICT,"Restaurant unavailable"));
        List<Priced> lines=new ArrayList<>();
        Set<UUID> seen=new HashSet<>();
        for(Line l:request.items) {
            if(!seen.add(l.item_id)) throw new ResponseStatusException(BAD_REQUEST,"Duplicate item");
            lines.add(db.sql("select id,name,price,cast(? as integer) quantity from menu_items where id=? and restaurant_id=?")
                .params(l.quantity,l.item_id,request.restaurant_id).query(Priced.class).optional().orElseThrow(()->new ResponseStatusException(BAD_REQUEST,"Unknown menu item")));
        }
        long subtotal=lines.stream().mapToLong(l->l.price*l.quantity).sum();
        long tax=(subtotal*5+50)/100,delivery=3000,total=subtotal+tax+delivery;
        var p=request.destination;
        db.sql("""
            insert into orders(id,customer_id,restaurant_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
            values(?,?,?,?,?,?,?,?,?,?,?,?,'PLACED')
            """).params(id,a.id(),request.restaurant_id,p.address(),p.latitude(),p.longitude(),restaurant.get("latitude"),restaurant.get("longitude"),subtotal,tax,delivery,total).update();
        for(Priced l:lines) db.sql("insert into order_items values(?,?,?,?,?)").params(id,l.id,l.name,l.price,l.quantity).update();
        db.sql("""
            with payment as (
                insert into payments(order_id,status) values(?,'PENDING') returning order_id
            ), recorded as (
                insert into order_history(order_id,status) select order_id,'PLACED' from payment returning order_id
            )
            insert into notifications(user_id,order_id,kind) select ?,order_id,'NEW_ORDER' from recorded
            """).params(id,request.restaurant_id).update();
        return new Created(id,"PLACED",total);
    }
    @Transactional
    public void change(Actor actor,UUID id,Change change) {
        var o=db.sql("select status,customer_id,restaurant_id from orders where id=? for update").param(id).query().listOfRows().stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
        String old=(String)o.get("status"), next=change.status;
        boolean valid=switch(next) {
            case "ACCEPTED","READY" -> {
                actor.require("RESTAURANT");
                actor.self((UUID)o.get("restaurant_id"));
                yield next.equals("READY")
                    ? old.equals("ACCEPTED")
                    : old.equals("PLACED") && db.sql("select status from payments where order_id=?")
                        .param(id).query(String.class).single().equals("SUCCEEDED");
            }
            case "CANCELLED" -> {
                actor.self((UUID)o.get(actor.role().equals("RESTAURANT")?"restaurant_id":"customer_id"));
                yield old.equals("PLACED") && change.reason!=null && !change.reason.isBlank();
            }
            case "PICKED_UP","DELIVERED" -> {
                actor.require("RIDER");
                actor.self(db.sql("select rider_id from assignments where order_id=?")
                    .param(id).query(UUID.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(CONFLICT, "Order unassigned")));
                yield next.equals("DELIVERED")?old.equals("PICKED_UP"):old.equals("READY");
            }
            default -> false;
        };
        if(!valid) throw new ResponseStatusException(CONFLICT,"Transition unavailable from "+old);
        db.sql("""
            with changed as (
                update orders set status=?,updated_at=now() where id=? returning id,customer_id,status
            ), recorded as (
                insert into order_history(order_id,status,reason) select id,status,? from changed
            ), queued as (
                insert into outbox(order_id) select id from changed where status='READY'
            )
            insert into notifications(user_id,order_id,kind) select customer_id,id,status from changed
            """).param(next).param(id).param(3,change.reason,java.sql.Types.VARCHAR).update();
        if(next.equals("DELIVERED")) {
            db.sql("update assignments set completed_at=now() where order_id=?").param(id).update();
            db.sql("update riders set active=active-1 where id=?").param(actor.id()).update();
        }
    }
    public Map<String,Object> details(Actor actor,UUID id) {
        var order=db.sql("""
            select o.*,p.status payment_status,a.rider_id from orders o join payments p on p.order_id=o.id
            left join assignments a on a.order_id=o.id where o.id=? and (o.customer_id=? or o.restaurant_id=? or a.rider_id=? or ?='ADMIN')
            """).params(id,actor.id(),actor.id(),actor.id(),actor.role()).query().listOfRows().stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
        var result=new LinkedHashMap<>(order);
        result.put("items",db.sql("select item_id,name,price,quantity from order_items where order_id=?").param(id).query().listOfRows());
        result.put("history",db.sql("select status,at,reason from order_history where order_id=? order by id").param(id).query().listOfRows());
        return result;
    }
    public List<Map<String,Object>> list(Actor a,int page,String status) {
        return db.sql("""
            select o.id,o.status,o.total,o.created_at from orders o left join assignments d on d.order_id=o.id
            where (customer_id=? or restaurant_id=? or rider_id=? or ?='ADMIN') and (?='' or o.status=? or (?='ACTIVE' and o.status not in ('CANCELLED','DELIVERED')))
            order by o.created_at desc,o.id limit 100 offset ?
            """).params(a.id(),a.id(),a.id(),a.role(),status,status,status,Math.max(0L,page)*100).query().listOfRows();
    }
}


