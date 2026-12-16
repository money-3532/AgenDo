package agendo.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

public final class PhaseClock extends Clock {
    private final java.util.concurrent.atomic.AtomicReference<Instant> now;
    private final ZoneId zone;

    public PhaseClock() {
        this(new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-11-29T04:00:00Z")),
                ZoneOffset.UTC);
    }

    private PhaseClock(java.util.concurrent.atomic.AtomicReference<Instant> now, ZoneId zone) {
        this.now = now;
        this.zone = zone;
    }

    public void set(Instant instant) {
        now.set(instant);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new PhaseClock(now, zone);
    }

    @Override
    public Instant instant() {
        return now.get();
    }
}
