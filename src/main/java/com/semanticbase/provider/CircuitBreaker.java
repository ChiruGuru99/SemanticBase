package com.semanticbase.provider;

import java.time.Clock;
import java.time.Duration;

final class CircuitBreaker {
    enum State { CLOSED, OPEN, HALF_OPEN }

    private final int failureThreshold;
    private final long openMillis;
    private final Clock clock;
    private State state = State.CLOSED;
    private int failures;
    private long openedAt;

    CircuitBreaker(int failureThreshold, Duration openDuration) {
        this(failureThreshold, openDuration, Clock.systemUTC());
    }

    CircuitBreaker(int failureThreshold, Duration openDuration, Clock clock) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openMillis = Math.max(1, openDuration.toMillis());
        this.clock = clock;
    }

    synchronized boolean tryAcquire() {
        if (state == State.CLOSED) return true;
        if (state == State.OPEN && clock.millis() - openedAt >= openMillis) {
            state = State.HALF_OPEN;
            return true;
        }
        return false;
    }

    synchronized void success() {
        state = State.CLOSED;
        failures = 0;
    }

    synchronized void failure() {
        if (state == State.HALF_OPEN || ++failures >= failureThreshold) {
            state = State.OPEN;
            openedAt = clock.millis();
        }
    }

    synchronized State state() {
        return state;
    }
}
