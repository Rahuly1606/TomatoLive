package live.tomato.support;

import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
class ProviderBudget {
    private static final DefaultRedisScript<Long> RESERVE=new DefaultRedisScript<>("""
        local function take(key)
          local n=redis.call('INCR',key)
          if n==1 then redis.call('EXPIRE',key,60) end
          return n
        end
        if take(KEYS[1])>12 or take(KEYS[2])>120 then return 0 end
        return 1
        """,Long.class);
    private final StringRedisTemplate redis;
    ProviderBudget(StringRedisTemplate redis) { this.redis=redis; }
    boolean reserve(UUID customer) {
        try {
            return Long.valueOf(1).equals(redis.execute(RESERVE,List.of("support:customer:"+customer,"support:total")));
        } catch(DataAccessException unavailable) {
            return false;
        }
    }
}
