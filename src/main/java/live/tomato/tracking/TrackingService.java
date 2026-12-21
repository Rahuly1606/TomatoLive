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
        var row=db.sql("""
            select o.status,o.pickup_lat,o.pickup_lng,o.latitude,o.longitude,d.rider_id,r.active,r.available,p.status payment_status,
            o.updated_at<now()-interval '15 minutes' prep_overdue,
            (select reason from dispatch_attempts where order_id=o.id order by id desc limit 1) reason
            from orders o join payments p on p.order_id=o.id left join assignments d on d.order_id=o.id left join riders r on r.id=d.rider_id
            where o.id=? and o.customer_id=?
            """).params(order,a.id()).query().listOfRows().stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Unknown order"));
        String status=(String)row.get("status");
        UUID rider=(UUID)row.get("rider_id");
        boolean finished=Set.of("DELIVERED","CANCELLED").contains(status);
        var gps=rider==null || finished?null:locations.latest(rider).orElse(null);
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
        String delay=switch(status) {
            case "PLACED" -> "SUCCEEDED".equals(row.get("payment_status"))?"Awaiting restaurant acceptance":"Awaiting successful payment";
            case "ACCEPTED" -> Boolean.TRUE.equals(row.get("prep_overdue"))?"Restaurant preparation exceeds the 15-minute estimate":"Restaurant preparing order";
            case "DELIVERED","CANCELLED" -> "Order closed";
            default -> rider==null ? switch(Objects.toString(row.get("reason"),"")) {
                case "NO_ELIGIBLE_RIDER" -> "No nearby eligible rider";
                case "EXPIRED" -> "Rider offer expired";
                case "OFFERED" -> "Waiting for rider response";
                default -> "Awaiting assignment";
            } : gps==null?"Rider location unavailable":(int)row.get("active")>1?"Rider carrying multiple orders":"Delivery in progress";
        };
        Boolean online=rider==null || finished?null:Boolean.TRUE.equals(row.get("available")) && gps!=null;
        return new Snapshot(order,status,rider,gps,online,eta,(String)row.get("payment_status"),delay);
    }
    public static double distance(double a,double b,double c,double d) {
        double x=Math.pow(Math.sin(Math.toRadians(c-a)/2),2)+Math.cos(Math.toRadians(a))*Math.cos(Math.toRadians(c))*Math.pow(Math.sin(Math.toRadians(d-b)/2),2);
        return 6371*2*Math.asin(Math.sqrt(Math.min(1,x)));
    }
}
