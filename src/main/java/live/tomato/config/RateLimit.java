package live.tomato.config;
import java.io.IOException;
import java.util.List;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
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
    private static final DefaultRedisScript<Long> COUNT=new DefaultRedisScript<>("""
        local n=redis.call('INCR',KEYS[1])
        if n==1 then redis.call('EXPIRE',KEYS[1],60) end
        return n
        """,Long.class);
    RateLimit(StringRedisTemplate redis) { this.redis=redis; }
    protected boolean shouldNotFilter(HttpServletRequest req) { return !req.getRequestURI().startsWith("/api/"); }
    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws IOException,ServletException {
        String path=req.getRequestURI();
        boolean auth=path.startsWith("/api/auth/"), eval=path.equals("/api/eval/actors");
        String group=auth?"auth":eval?"eval":"api";
        Long count;
        try {
            count=redis.execute(COUNT,List.of("limit:"+group+":"+req.getRemoteAddr()));
        } catch (org.springframework.dao.DataAccessException unavailable) {
            res.setStatus(503);
            res.setHeader("Retry-After","3");
            res.setContentType("application/json");
            res.getWriter().write("{\"status\":503,\"message\":\"Request service temporarily unavailable\"}");
            return;
        }
        if(count!=null && count>(auth?60:eval?4:30000)) {
            res.setStatus(429);res.setHeader("Retry-After","60");res.setContentType("application/json");
            res.getWriter().write("{\"status\":429,\"message\":\"Request limit reached\"}");
            return;
        }
        chain.doFilter(req,res);
    }
}
