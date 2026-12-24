package live.tomato.config;

import java.io.IOException;
import java.util.UUID;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import live.tomato.common.Errors.ErrorBody;
import org.slf4j.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.ObjectMapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE+5)
class ApiRequests extends OncePerRequestFilter {
    private static final Logger LOG=LoggerFactory.getLogger("tomato.http");
    private final ObjectMapper json;

    ApiRequests(ObjectMapper json) { this.json=json; }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws IOException,ServletException {
        String id=UUID.randomUUID().toString();
        response.setHeader("X-Request-ID",id);
        long start=System.nanoTime();
        try(var context=MDC.putCloseable("request_id",id)) {
            try {
                chain.doFilter(request,response);
            } catch(ServletException | RuntimeException failure) {
                if(response.isCommitted() || request.isAsyncStarted()) throw failure;
                boolean temporary=false;
                for(Throwable cause=failure;cause!=null;cause=cause.getCause()) {
                    if(cause instanceof TransientDataAccessException || cause instanceof DataAccessResourceFailureException
                            || cause instanceof org.springframework.transaction.CannotCreateTransactionException
                            || cause instanceof org.springframework.data.redis.RedisConnectionFailureException) {
                        temporary=true;
                        break;
                    }
                }
                LOG.atError().addKeyValue("failure",failure.getClass().getSimpleName()).log("API request failed");
                var status=temporary?HttpStatus.SERVICE_UNAVAILABLE:HttpStatus.INTERNAL_SERVER_ERROR;
                response.resetBuffer();
                response.setStatus(status.value());
                response.setContentType("application/json");
                if(temporary) response.setHeader("Retry-After","3");
                json.writeValue(response.getOutputStream(),ErrorBody.of(status,temporary?
                    "Request service temporarily unavailable":"Request could not be completed",request));
            } finally {
                if(request.isAsyncStarted()) {
                    try {
                        request.getAsyncContext().addListener(new Completion(id,start,response));
                    } catch(IllegalStateException completed) {
                        finish(id,start,response,"completed");
                    }
                }
                LOG.atInfo().addKeyValue("method",request.getMethod())
                    .addKeyValue("route",request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
                    .addKeyValue("status",response.getStatus()).addKeyValue("async",request.isAsyncStarted())
                    .log("HTTP request");
            }
        }
    }

    private static void finish(String id,long start,HttpServletResponse response,String outcome) {
        LOG.atInfo().addKeyValue("request_id",id).addKeyValue("status",response.getStatus())
            .addKeyValue("elapsed_ms",(System.nanoTime()-start)/1_000_000)
            .addKeyValue("outcome",outcome).log("Async HTTP completion");
    }

    private static final class Completion implements AsyncListener {
        private final String id;
        private final long start;
        private final HttpServletResponse response;
        private volatile String outcome="completed";

        Completion(String id,long start,HttpServletResponse response) {
            this.id=id;
            this.start=start;
            this.response=response;
        }
        public void onError(AsyncEvent event) { outcome="error"; }
        public void onTimeout(AsyncEvent event) { outcome="timeout"; }
        public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
        public void onComplete(AsyncEvent event) { finish(id,start,response,outcome); }
    }
}
