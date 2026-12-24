package live.tomato.tracking;

import java.util.UUID;
import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TrackingAdmissionTest {
    @Test void independentSnapshotChangesAreVisibleWithoutRedundantFrames() {
        UUID id=UUID.randomUUID(),rider=UUID.randomUUID();
        var before=new TrackingService.Snapshot(id,"READY",rider,null,true,10,"PENDING","Waiting");
        assertThat(TrackingController.changes(before,before)).isEmpty();
        for(var after:java.util.List.of(
                new TrackingService.Snapshot(id,"READY",rider,null,false,10,"PENDING","Waiting"),
                new TrackingService.Snapshot(id,"READY",rider,null,true,10,"SUCCEEDED","Waiting"),
                new TrackingService.Snapshot(id,"READY",rider,null,true,10,"PENDING","Overdue")))
            assertThat(TrackingController.changes(before,after)).containsExactly("snapshot");
        var picked=new TrackingService.Snapshot(id,"PICKED_UP",rider,null,true,8,"SUCCEEDED","Collected");
        assertThat(TrackingController.changes(before,picked)).containsExactly("order_status","eta_updated");
    }

    @Test void overloadSkipsLookupAndFailedLookupsReturnPermits() throws Exception {
        var tracking=mock(TrackingService.class);
        var controller=new TrackingController(tracking,null,new ObjectMapper());
        var jwt=Jwt.withTokenValue("test").header("alg","HS256").subject(UUID.randomUUID().toString())
            .claim("scope","CUSTOMER").build();
        var request=new MockHttpServletRequest();
        var response=new MockHttpServletResponse();
        int capacity=controller.slots.drainPermits();
        var out=new ByteArrayOutputStream();
        controller.stream(jwt,UUID.randomUUID(),request,response).getBody().writeTo(out);
        assertThat(out.toString()).contains("event: retry_later");
        verifyNoInteractions(tracking);
        controller.slots.release(capacity);
        when(tracking.snapshot(any(),any())).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND));
        assertThatThrownBy(()->controller.stream(jwt,UUID.randomUUID(),request,response)).hasMessageContaining("404");
        assertThat(controller.slots.availablePermits()).isEqualTo(capacity);
    }
}
