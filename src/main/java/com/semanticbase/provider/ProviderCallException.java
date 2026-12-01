package com.semanticbase.provider;

public class ProviderCallException extends RuntimeException {
    private final String dependency;
    private final boolean timeout;

    public ProviderCallException(String dependency, String operation, Throwable cause, boolean timeout) {
        super("Provider " + operation + (timeout ? " timed out" : " is unavailable"), cause);
        this.dependency = dependency;
        this.timeout = timeout;
    }

    public ProviderCallException(String dependency, String operation, boolean timeout) {
        this(dependency, operation, null, timeout);
    }

    public String dependency() { return dependency; }
    public boolean timeout() { return timeout; }
}
