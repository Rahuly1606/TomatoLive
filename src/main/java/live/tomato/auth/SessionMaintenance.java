package live.tomato.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class SessionMaintenance {
    private final JdbcClient db;

    SessionMaintenance(JdbcClient db) {
        this.db=db;
    }

    @Scheduled(fixedDelay=3600000)
    void cleanSessions() {
        db.sql("delete from sessions where expires_at<now()").update();
    }
}
