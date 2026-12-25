package live.tomato.order;
import java.util.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import live.tomato.common.Actor;
import live.tomato.dispatch.DispatchActivity;
import live.tomato.common.Place;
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
    private final DispatchActivity activity;
    OrderService(JdbcClient db,ObjectMapper json,DispatchActivity activity) {
        this.activity=activity;
        this.db=db; this.json=json;
    }
    public record Line(@NotNull UUID item_id,@Min(1) @Max(100) int quantity) {}
    public record Create(@NotNull UUID restaurant_id,@NotNull @Valid Place destination,@NotEmpty @Size(max=100) List<@NotNull @Valid Line> items) {}
    public record Created(UUID id,String status,long total) {}
    public record Change(@NotBlank String status,@Size(max=500) String reason) {}
    record Priced(UUID id,String name,long price,int quantity) {}
    private record MenuRow(double latitude,double longitude,UUID id,String name,long price) {}
    @Transactional
    public Created create(Actor a,String key,Create request) {
        a.require("CUSTOMER");
        if(!key.matches("[A-Za-z0-9._:-]{1,128}")) throw new ResponseStatusException(BAD_REQUEST,
            "Idempotency-Key must contain 1 to 128 ASCII letters, digits, periods, underscores, colons or hyphens");
        UUID id=UUID.randomUUID();
        String payload=json.writeValueAsString(request);
        int inserted=db.sql("insert into order_keys values(?,?,replay_fingerprint(?::jsonb)::text,?) on conflict do nothing").params(a.id(),key,payload,id).update();
        if(inserted==0) {
            return db.sql("""
                select o.id,'PLACED' as status,o.total from orders o join order_keys k on k.order_id=o.id
                where k.customer_id=? and k.request_key=? and k.payload::jsonb in (?::jsonb,replay_fingerprint(?::jsonb))
                """).params(a.id(),key,payload,payload).query(Created.class).optional()
                .orElseThrow(()->new ResponseStatusException(CONFLICT,"Key already used with different order data"));
        }
        // Keep request order so duplicate and missing items fail in the same order as submitted.
        var menu=db.sql("""
            select r.latitude,r.longitude,m.id,m.name,m.price
            from restaurants r join accounts a on a.id=r.id
            cross join jsonb_array_elements(cast(? as jsonb)->'items') with ordinality as line(item,position)
            left join menu_items m on m.restaurant_id=r.id and m.id=cast(line.item->>'item_id' as uuid)
            where r.id=? and r.available and a.enabled
              and a.evaluation_run is not distinct from (select evaluation_run from accounts where id=?)
            order by line.position for share of a
            """).params(payload,request.restaurant_id,a.id()).query((rs,n)->new MenuRow(rs.getDouble(1),rs.getDouble(2),
                rs.getObject(3,UUID.class),rs.getString(4),rs.getLong(5))).list();
        if(menu.isEmpty()) throw new ResponseStatusException(CONFLICT,"Restaurant unavailable");
        var restaurant=menu.getFirst();
        List<Priced> lines=new ArrayList<>();
        Set<UUID> seen=new HashSet<>();
        for(int i=0;i<request.items.size();i++) {
            Line l=request.items.get(i);
            if(!seen.add(l.item_id)) throw new ResponseStatusException(BAD_REQUEST,"Duplicate item");
            var item=menu.get(i);
            if(item.id==null) throw new ResponseStatusException(BAD_REQUEST,"Unknown menu item");
            lines.add(new Priced(item.id,item.name,item.price,l.quantity));
        }
        long subtotal=lines.stream().mapToLong(l->l.price*l.quantity).sum();
        long tax=(subtotal*5+50)/100,delivery=3000,total=subtotal+tax+delivery;
        var p=request.destination;
        db.sql("""
            with placed as (
                insert into orders(id,customer_id,restaurant_id,address,latitude,longitude,pickup_lat,pickup_lng,subtotal,tax,delivery,total,status)
                values(?,?,?,?,?,?,?,?,?,?,?,?,'PLACED') returning id
            ), items as (
                insert into order_items(order_id,item_id,name,price,quantity)
                select p.id,i.id,i.name,i.price,i.quantity from placed p
                cross join jsonb_to_recordset(cast(? as jsonb)) as i(id uuid,name text,price bigint,quantity int)
            ), payment as (
                insert into payments(order_id,status) select id,'PENDING' from placed returning order_id
            ), recorded as (
                insert into order_history(order_id,status) select order_id,'PLACED' from payment returning order_id
            )
            insert into notifications(user_id,order_id,kind) select ?,order_id,'NEW_ORDER' from recorded
            """).params(id,a.id(),request.restaurant_id,p.address(),p.latitude(),p.longitude(),restaurant.latitude,
                restaurant.longitude,subtotal,tax,delivery,total,json.writeValueAsString(lines),request.restaurant_id).update();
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
                update orders set status=?,updated_at=clock_timestamp() where id=? returning id,customer_id,status
            ), recorded as (
                insert into order_history(order_id,status,reason) select id,status,? from changed
            ), queued as (
                insert into outbox(order_id) select id from changed where status='READY'
            ), completed as (
                update assignments a set completed_at=clock_timestamp() from changed c
                where c.status='DELIVERED' and a.order_id=c.id returning a.rider_id
            ), released as (
                update riders r set active=r.active-1 from completed c where r.id=c.rider_id
            )
            insert into notifications(user_id,order_id,kind) select customer_id,id,status from changed
            """).param(next).param(id).param(3,change.reason,java.sql.Types.VARCHAR).update();
        if("READY".equals(next)) activity.wakeAfterCommit();
    }
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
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
        return list(a,page,status,null);
    }
    public List<Map<String,Object>> list(Actor a,int page,String status,UUID after) {
        // Each authenticated account has one role. Avoid a cross-table OR and an
        // assignment join on every page for customers, restaurants and admins.
        String scope=switch(a.role()) {
            case "CUSTOMER" -> "where o.customer_id=:actor";
            case "RESTAURANT" -> "where o.restaurant_id=:actor";
            case "RIDER" -> "join assignments d on d.order_id=o.id where d.rider_id=:actor";
            case "ADMIN" -> "where true";
            default -> throw new ResponseStatusException(FORBIDDEN,"Unknown role");
        };
        String filter=switch(status) {
            case "" -> "";
            case "ACTIVE" -> " and o.status not in ('CANCELLED','DELIVERED')";
            default -> " and o.status=:status";
        };
        if(after!=null) {
            if(page!=0) throw new ResponseStatusException(BAD_REQUEST,"Use page or after");
            // Authorize the anchor independently of its current status.
            var cursor=db.sql("select o.created_at from orders o "+scope+" and o.id=:id")
                .param("actor",a.id()).param("id",after).query(java.time.OffsetDateTime.class).optional()
                .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
            String seek=" and (o.created_at<:at or (o.created_at=:at and o.id>:after))";
            return db.sql("select o.id,o.status,o.total,o.created_at from orders o "+scope+filter+seek+
                " order by o.created_at desc,o.id limit 100").param("actor",a.id()).param("status",status)
                .param("at",cursor).param("after",after).query().listOfRows();
        }
        return db.sql("select o.id,o.status,o.total,o.created_at from orders o "+scope+filter+
            " order by o.created_at desc,o.id limit 100 offset :offset")
            .param("actor",a.id()).param("status",status).param("offset",Math.max(0L,page)*100).query().listOfRows();
    }
}


