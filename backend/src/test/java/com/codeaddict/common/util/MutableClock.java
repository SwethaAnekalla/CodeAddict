package com.codeaddict.common.util;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

public class MutableClock extends Clock {

    private final ZoneId zone;
    private Instant instant;

    public MutableClock(Instant instant) {
        this(instant, ZoneOffset.UTC);
    }

    public MutableClock(Instant instant, ZoneId zone) {
        this.instant = instant.truncatedTo(ChronoUnit.MILLIS);
        this.zone = zone;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
        return new MutableClock(instant, newZone);
    }

    @Override
    public synchronized Instant instant() {
        return instant;
    }

    public synchronized void advance(Duration duration) {
        instant = instant.plus(duration);
    }

    public synchronized void reset(Instant newInstant) {
        instant = newInstant.truncatedTo(ChronoUnit.MILLIS);
    }
}
