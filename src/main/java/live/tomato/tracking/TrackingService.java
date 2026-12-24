package live.tomato.tracking;
import java.util.*;
import live.tomato.common.Actor;
import live.tomato.rider.Locations;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
public class TrackingService {
    private final JdbcClient db;
    private final Locations locations;
    private final double speed;
    TrackingService(JdbcClient db,Locations locations,@Value("${ETA_SPEED_KMH:22}") double speed) {
        if(speed<=0) throw new IllegalArgumentException("ETA speed must be positive");
        this.db=db; this.locations=locations; this.speed=speed;
    }
    public record Snapshot(UUID order_id,String status,UUID rider_id,Locations.Ping rider_location,Boolean rider_online,Integer eta_minutes,String payment_status,String delay) {}
    public Snapshot snapshot(Actor a,UUID order) {
        a.require("CUSTOMER");
        return snapshot(order,orderFacts(order,a));
    }
    public record DelayReport(UUID order_id,String status,String category,String reason) {}
    public DelayReport delayForOperations(Actor actor,UUID order) {
        actor.require("ADMIN");
        var row=orderFacts(order,actor);
        String status=(String)row.get("status");
        UUID rider=(UUID)row.get("rider_id");
        boolean fresh=rider!=null && !Set.of("CANCELLED","DELIVERED").contains(status) && locations.latest(rider).isPresent();
        Delay delay=classify(row,status,rider,fresh);
        return new DelayReport(order,status,delay.name(),delay.description);
    }
    private static final String FACTS="""
            select o.id,o.customer_id,o.status,o.pickup_lat,o.pickup_lng,o.latitude,o.longitude,d.rider_id,r.active,r.available,p.status payment_status,
            o.updated_at<now()-interval '15 minutes' prep_overdue,
            (select reason from dispatch_attempts where order_id=o.id order by id desc limit 1) reason
            from orders o join payments p on p.order_id=o.id left join assignments d on d.order_id=o.id left join riders r on r.id=d.rider_id
            """;

    private final StreamBatch<UUID,Map<String,Object>> periodic=new StreamBatch<>(this::loadOrders);

    private Map<UUID,Map<String,Object>> loadOrders(Set<UUID> ids) {
        var rows=new HashMap<UUID,Map<String,Object>>();
        for(var row:db.sql(FACTS+" where o.id in (:ids)").param("ids",ids).query().listOfRows())
            rows.put((UUID)row.get("id"),row);
        return rows;
    }

    Snapshot periodicSnapshot(Actor owner,UUID order) {
        owner.require("CUSTOMER");
        var row=periodic.read(order);
        if(row==null || !owner.id().equals(row.get("customer_id")))
            throw new ResponseStatusException(NOT_FOUND,"Unknown order");
        return snapshot(order,row);
    }

    private Map<String,Object> orderFacts(UUID order,Actor actor) {
        return db.sql(FACTS+"""
            where o.id=? and (o.customer_id=? or ?)
            """).params(order,actor.id(),"ADMIN".equals(actor.role())).query().listOfRows().stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
    }
    // Use the already authorized order view. Only GPS is sampled outside PostgreSQL.
    public Integer etaForDetails(Map<String,Object> row) {
        String status=(String)row.get("status");
        UUID rider=(UUID)row.get("rider_id");
        return estimate(row,status,rider,currentPosition(status,rider));
    }
    private Locations.Ping currentPosition(String status,UUID rider) {
        return rider==null || Set.of("DELIVERED","CANCELLED").contains(status)
            ? null : locations.latest(rider).orElse(null);
    }
    private Integer estimate(Map<String,Object> row,String status,UUID rider,Locations.Ping gps) {
        double pickupLat=(double)row.get("pickup_lat"),pickupLng=(double)row.get("pickup_lng");
        double lat=(double)row.get("latitude"),lng=(double)row.get("longitude");
        double km=distance(pickupLat,pickupLng,lat,lng);
        int handling=Set.of("PLACED","ACCEPTED").contains(status)?15:3;
        if(gps!=null) {
            if(status.equals("PICKED_UP")) { km=distance(gps.latitude(),gps.longitude(),lat,lng); handling=0; }
            else km+=distance(gps.latitude(),gps.longitude(),pickupLat,pickupLng);
        }
        Integer eta=(int)Math.max(1,Math.ceil(km*60/speed)+handling);
        if(rider!=null && gps==null || status.equals("CANCELLED")) eta=null;
        if(status.equals("DELIVERED")) eta=0;
        return eta;
    }
    private Snapshot snapshot(UUID order,Map<String,Object> row) {
        String status=(String)row.get("status");
        UUID rider=(UUID)row.get("rider_id");
        boolean finished=Set.of("DELIVERED","CANCELLED").contains(status);
        var gps=currentPosition(status,rider);
        Integer eta=estimate(row,status,rider,gps);
        String delay=classify(row,status,rider,gps!=null).description;
        Boolean online=rider==null || finished?null:Boolean.TRUE.equals(row.get("available")) && gps!=null;
        return new Snapshot(order,status,rider,gps,online,eta,(String)row.get("payment_status"),delay);
    }
    private enum Delay {
        ACCEPTANCE("Awaiting restaurant acceptance"), PAYMENT("Awaiting successful payment"),
        PREPARATION_OVERDUE("Restaurant preparation exceeds the 15-minute estimate"), PREPARING("Restaurant preparing order"),
        CLOSED("Order closed"), NO_ELIGIBLE_RIDER("No nearby eligible rider"), OFFER_EXPIRED("Rider offer expired"),
        DISPATCH_FAILURE("Dispatch requires operator review"),
        OFFER_PENDING("Waiting for rider response"), UNASSIGNED("Awaiting assignment"),
        LOCATION_UNAVAILABLE("Rider location unavailable"), MULTIPLE_ORDERS("Rider has multiple active deliveries"),
        AWAITING_PICKUP("Rider assigned, awaiting pickup"),
        IN_TRANSIT("Delivery in progress");

        final String description;
        Delay(String description) { this.description=description; }
    }
    private static Delay classify(Map<String,Object> row,String status,UUID rider,boolean fresh) {
        return switch(status) {
            case "PLACED" -> "SUCCEEDED".equals(row.get("payment_status"))?Delay.ACCEPTANCE:Delay.PAYMENT;
            case "ACCEPTED" -> Boolean.TRUE.equals(row.get("prep_overdue"))?Delay.PREPARATION_OVERDUE:Delay.PREPARING;
            case "DELIVERED","CANCELLED" -> Delay.CLOSED;
            default -> rider==null ? switch(Objects.toString(row.get("reason"),"")) {
                case "NO_ELIGIBLE_RIDER" -> Delay.NO_ELIGIBLE_RIDER;
                case "EXPIRED" -> Delay.OFFER_EXPIRED;
                case "OFFERED" -> Delay.OFFER_PENDING;
                case "QUEUE_FAILURE","DISPATCH_TIMEOUT" -> Delay.DISPATCH_FAILURE;
                default -> Delay.UNASSIGNED;
            } : !fresh?Delay.LOCATION_UNAVAILABLE:"READY".equals(status)?Delay.AWAITING_PICKUP:
                (int)row.get("active")>1?Delay.MULTIPLE_ORDERS:Delay.IN_TRANSIT;
        };
    }
    public static double distance(double a,double b,double c,double d) {
        double x=Math.pow(Math.sin(Math.toRadians(c-a)/2),2)+Math.cos(Math.toRadians(a))*Math.cos(Math.toRadians(c))*Math.pow(Math.sin(Math.toRadians(d-b)/2),2);
        return 6371*2*Math.asin(Math.sqrt(Math.min(1,x)));
    }
}
