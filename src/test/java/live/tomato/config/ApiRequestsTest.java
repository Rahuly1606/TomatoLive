package live.tomato.config;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

class ApiRequestsTest {
    @Test void dependencyAndUnexpectedFailuresHaveSafeBodiesAndSeparateRetryRules() throws Exception {
        var json=new ObjectMapper();
        var filter=new ApiRequests(json);
        for(int status:new int[]{503,500}) {
            var request=new MockHttpServletRequest("GET","/api/me");
            var response=new MockHttpServletResponse();
            filter.doFilter(request,response,(req,res)->{
                assertThat(org.slf4j.MDC.get("request_id")).isEqualTo(response.getHeader("X-Request-ID"));
                if(status==503) throw new ServletException(new DataAccessResourceFailureException("sensitive"));
                throw new IllegalStateException("sensitive");
            });
            assertThat(org.slf4j.MDC.get("request_id")).isNull();
            assertThat(response.getStatus()).isEqualTo(status);
            assertThat(response.getHeader("Retry-After")).isEqualTo(status==503?"3":null);
            assertThat(response.getContentAsString()).doesNotContain("sensitive");
            var body=json.readTree(response.getContentAsByteArray());
            assertThat(body.size()).isEqualTo(5);
            assertThat(body.path("status").asInt()).isEqualTo(status);
        }
    }
}
