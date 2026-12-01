package com.semanticbase.protection;

public class RateLimitUnavailableException extends RuntimeException {

    public RateLimitUnavailableException() {
        super("Shared rate limiter is unavailable");
    }
}
