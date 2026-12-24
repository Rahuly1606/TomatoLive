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
    // Also sweep legacy GEO entries and regions where nobody is searching.
    // The existence check and removal run atomically with respect to UPDATE.
    private static final DefaultRedisScript<Long> SWEEP=new DefaultRedisScript<>("""
        local page=redis.call('ZSCAN',KEYS[1],redis.call('GET',KEYS[2]) or '0','COUNT',256)
        local removed=0
        for i=1,#page[2],2 do
          local id=page[2][i]
          if redis.call('EXISTS','location:'..id)==0 then
            removed=removed+redis.call('ZREM',KEYS[1],id)
          end
        end
        redis.call('SET',KEYS[2],page[1],'EX',3600)
        return removed
        """,Long.class);
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=5000,initialDelay=5000)
    public void sweepStaleLocations() {
        redis.execute(SWEEP,List.of(GEO,"tomato:geo-sweep"));
    }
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
    public boolean isFresh(UUID rider) {
        return Boolean.TRUE.equals(redis.hasKey("location:"+rider));
    }
    public Optional<Ping> latest(UUID rider) {
        var data=redis.opsForHash().entries("location:"+rider);
        if(data.isEmpty()) return Optional.empty();
        return Optional.of(new Ping(Double.valueOf(data.get("latitude").toString()),Double.valueOf(data.get("longitude").toString()),
            Instant.ofEpochMilli(Long.parseLong(data.get("time").toString()))));
    }
    private static final DefaultRedisScript<List> NEARBY=new DefaultRedisScript<>("""
        local args={'FROMLONLAT',ARGV[1],ARGV[2],'BYRADIUS',ARGV[3],'km','ASC','WITHDIST'}
        local limit=tonumber(ARGV[4])
        if limit>0 then
          table.insert(args,'COUNT')
          table.insert(args,limit+1)
        end
        local ranked=redis.call('GEOSEARCH',KEYS[1],unpack(args))
        local truncated=limit>0 and #ranked>limit
        if truncated then table.remove(ranked) end
        local ids,distances,stale={},{},{}
        for _,entry in ipairs(ranked) do
          local id=entry[1]
          if redis.call('EXISTS','location:'..id)==1 then
            table.insert(ids,id)
            table.insert(distances,entry[2])
          else
            stale[#stale+1]=id
            if #stale==128 then
              redis.call('ZREM',KEYS[1],unpack(stale))
              stale={}
            end
          end
        end
        if #stale>0 then redis.call('ZREM',KEYS[1],unpack(stale)) end
        return {table.concat(ids,','),table.concat(distances,','),truncated and '1' or '0'}
        """,List.class);
    public List<String> nearby(double lat,double lng) {
        String ids=ranked(lat,lng).ids();
        return ids.isEmpty()?List.of():List.of(ids.split(","));
    }
    // Return two aligned columns for the PostgreSQL unnest query in distance order.
    public record Ranked(String ids,String distances,boolean truncated) {}
    public Ranked nearest(double lat,double lng) { return ranked(lat,lng,64); }
    public Ranked ranked(double lat,double lng) {
        return ranked(lat,lng,0);
    }
    private Ranked ranked(double lat,double lng,int limit) {
        List<?> columns=redis.execute(NEARBY,List.of(GEO),Double.toString(lng),Double.toString(lat),Double.toString(radiusKm),Integer.toString(limit));
        if(columns==null || columns.isEmpty()) return new Ranked("","",false);
        return new Ranked(columns.get(0).toString(),columns.get(1).toString(),"1".equals(columns.get(2)));
    }
    public record Candidate(String id,String distanceKm) {}
    public List<Candidate> candidates(double lat,double lng) {
        Ranked columns=ranked(lat,lng);
        if(columns.ids().isEmpty()) return List.of();
        String[] ids=columns.ids().split(","), distances=columns.distances().split(",");
        var result=new ArrayList<Candidate>(ids.length);
        for(int i=0;i<ids.length;i++) result.add(new Candidate(ids[i],distances[i]));
        return result;
    }
}
