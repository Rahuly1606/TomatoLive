package live.tomato.config;
import java.io.IOException;
import java.util.List;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import live.tomato.common.Errors.ErrorBody;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE+10)
class RateLimit extends OncePerRequestFilter {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private static final DefaultRedisScript<Long> COUNT=new DefaultRedisScript<>("""
        local n=redis.call('INCR',KEYS[1])
        if n==1 then redis.call('EXPIRE',KEYS[1],60) end
        if n>tonumber(ARGV[1]) then return 0 end
        local total=redis.call('INCR',KEYS[2])
        if total==1 then redis.call('EXPIRE',KEYS[2],60) end
        return total
        """,Long.class);
    RateLimit(StringRedisTemplate redis,ObjectMapper json) { this.redis=redis; this.json=json; }
    private void retry(HttpServletRequest req,HttpServletResponse res,HttpStatus status,String seconds,String message) throws IOException {
        res.setStatus(status.value());
        res.setHeader("Retry-After",seconds);
        res.setContentType("application/json");
        json.writeValue(res.getOutputStream(),ErrorBody.of(status,message,req));
    }
    protected boolean shouldNotFilter(HttpServletRequest req) { return !req.getRequestURI().startsWith("/api/"); }
    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
        String path=req.getRequestURI();
        boolean auth=path.startsWith("/api/auth/"), eval=path.equals("/api/eval/actors");
        boolean webhook=path.equals("/api/payments/webhook");
        String group=auth?"auth":eval?"eval":webhook?"webhook":"api";
        Long count;
        try {
            int peer=auth?60:eval?4:webhook?1200:30000;
            count=redis.execute(COUNT,List.of("limit:"+group+":"+req.getRemoteAddr(),"quota:"+group),Integer.toString(peer));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            org.slf4j.LoggerFactory.getLogger(RateLimit.class).atWarn()
                .addKeyValue("group",group)
                .addKeyValue("cause",unavailable.getMostSpecificCause().getClass().getSimpleName())
                .log("Redis rate check unavailable");
            retry(req,res,HttpStatus.SERVICE_UNAVAILABLE,"3","Request service temporarily unavailable");
            return;
        }
        if(count==null || count==0 || count>(auth?600:eval?12:webhook?6000:120000)) {
            retry(req,res,HttpStatus.TOO_MANY_REQUESTS,"60","Request limit reached");
            return;
        }
        chain.doFilter(req,res);
    }
}
