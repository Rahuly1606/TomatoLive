package live.tomato.tracking;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class TrackingServiceTest {
    @Test void straightLineDistanceUsesKilometers() {
        assertThat(TrackingService.distance(0,0,0,1)).isBetween(111.1,111.3);
        assertThat(TrackingService.distance(16,80,16,80)).isZero();
    }
}
