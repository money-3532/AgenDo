package agendo.notification.service;

import agendo.common.contract.PhasePorts.SessionActor;
import agendo.common.contract.PhasePorts.SessionExitHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;

@Component
class PushSessionExit implements SessionExitHandler {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    PushSessionExit(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    public void onExit(SessionActor actor) {
        jdbc.update("""
                UPDATE push_subscription SET revoked_at=?
                WHERE user_id=? AND session_id=? AND revoked_at IS NULL
                """, ReminderScheduleService.utc(clock.instant()), actor.userId().toJdbc(),
                PushSubscriptionService.uuid(actor.sessionId()));
    }
}
