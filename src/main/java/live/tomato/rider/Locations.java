package live.tomato.rider;
import java.time.Instant;
import java.util.*;
import jakarta.validation.constraints.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class Locations {
    public record Ping(@NotNull @DecimalMin("-85") @DecimalMax("85") Double latitude,
        @NotNull @DecimalMin("-180") @DecimalMax("180") Double longitude,@NotNull Instant timestamp) {}
    private static final String GEO="tomato:riders";
    private static final DefaultRedisScript<Long> UPDATE=new DefaultRedisScript<>("""
        local old=redis.call('HGET',KEYS[2],'time')
        if old and tonumber(old)>=tonumber(ARGV[4]) then return 0 end
        redis.call('GEOADD',KEYS[1],ARGV[2],ARGV[3],ARGV[1])
        redis.call('HSET',KEYS[2],'latitude',ARGV[3],'longitude',ARGV[2],'time',ARGV[4])
        redis.call('PEXPIREAT',KEYS[2],tonumber(ARGV[4])+60000)
        return 1
        """,Long.class);
    private final StringRedisTemplate redis;
    private final double radiusKm;
    public Locations(StringRedisTemplate redis) { this(redis,15); }
    @org.springframework.beans.factory.annotation.Autowired
    public Locations(StringRedisTemplate redis,
                     @org.springframework.beans.factory.annotation.Value("${DISPATCH_RADIUS_KM:15}") double radiusKm) {
        if (!Double.isFinite(radiusKm) || radiusKm <= 0)
            throw new IllegalArgumentException("DISPATCH_RADIUS_KM must be finite and positive");
        this.redis=redis;
        this.radiusKm=radiusKm;
    }
    public void update(UUID rider,Ping ping) {
        long now=System.currentTimeMillis();
        if(ping.timestamp.isAfter(Instant.ofEpochMilli(now+1000)) || !ping.timestamp.isAfter(Instant.ofEpochMilli(now-60000)))
            throw new ResponseStatusException(CONFLICT,"Location timestamp outside freshness window");
        Long changed=redis.execute(UPDATE,List.of(GEO,"location:"+rider),rider.toString(),ping.longitude.toString(),ping.latitude.toString(),Long.toString(ping.timestamp.toEpochMilli()));
        if(!Long.valueOf(1).equals(changed)) throw new ResponseStatusException(CONFLICT,"A newer location exists");
    }
    public Optional<Ping> latest(UUID rider) {
        var data=redis.opsForHash().entries("location:"+rider);
        if(data.isEmpty()) return Optional.empty();
        return Optional.of(new Ping(Double.valueOf(data.get("latitude").toString()),Double.valueOf(data.get("longitude").toString()),
            Instant.ofEpochMilli(Long.parseLong(data.get("time").toString()))));
    }
    private static final DefaultRedisScript<List> NEARBY=new DefaultRedisScript<>("""
        local ranked=redis.call('GEOSEARCH',KEYS[1],'FROMLONLAT',ARGV[1],ARGV[2],'BYRADIUS',ARGV[3],'km','ASC','WITHDIST')
        local fresh={}
        for _,entry in ipairs(ranked) do
          local id=entry[1]
          if redis.call('EXISTS','location:'..id)==1 then
            table.insert(fresh,id)
            table.insert(fresh,entry[2])
          else redis.call('ZREM',KEYS[1],id) end
        end
        return fresh
        """,List.class);
    public List<String> nearby(double lat,double lng) {
        return candidates(lat,lng).stream().map(Candidate::id).toList();
    }
    public record Candidate(String id,String distanceKm) {}
    public List<Candidate> candidates(double lat,double lng) {
        List<?> members=redis.execute(NEARBY,List.of(GEO),Double.toString(lng),Double.toString(lat),Double.toString(radiusKm));
        if(members==null) return List.of();
        var result=new ArrayList<Candidate>(members.size()/2);
        for(int i=0;i<members.size();i+=2)
            result.add(new Candidate(members.get(i).toString(),members.get(i+1).toString()));
        return result;
    }
}
