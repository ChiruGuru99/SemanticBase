package com.semanticbase.ingestion.pipeline;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties("semanticbase.ingestion")
public class IngestionProperties {

    private boolean enabled = true;
    private Duration pollInterval = Duration.ofSeconds(1);
    private Duration startupDelay = Duration.ZERO;
    @Min(1)
    private int jobsPerPoll = 10;
    private Duration leaseDuration = Duration.ofMinutes(5);
    @Min(1)
    private int maxAttempts = 5;
    private Duration retryInitialDelay = Duration.ofSeconds(2);
    private Duration retryMaxDelay = Duration.ofMinutes(5);
    private Duration stagedBytesRetention = Duration.ofHours(24);
    @Min(1)
    private long maxStagedBytesPerTenant = 1L << 30;
    private Duration cleanupInterval = Duration.ofHours(1);

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public void setPollInterval(Duration pollInterval) {
        this.pollInterval = positive(pollInterval, "poll-interval");
    }

    public Duration getStartupDelay() {
        return startupDelay;
    }

    public void setStartupDelay(Duration startupDelay) {
        if (startupDelay == null || startupDelay.isNegative()) {
            throw new IllegalArgumentException("startup-delay must not be negative");
        }
        this.startupDelay = startupDelay;
    }

    public int getJobsPerPoll() {
        return jobsPerPoll;
    }

    public void setJobsPerPoll(int jobsPerPoll) {
        this.jobsPerPoll = jobsPerPoll;
    }

    public Duration getLeaseDuration() {
        return leaseDuration;
    }

    public void setLeaseDuration(Duration leaseDuration) {
        this.leaseDuration = positive(leaseDuration, "lease-duration");
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public Duration getRetryInitialDelay() {
        return retryInitialDelay;
    }

    public void setRetryInitialDelay(Duration retryInitialDelay) {
        this.retryInitialDelay = positive(retryInitialDelay, "retry-initial-delay");
    }

    public Duration getRetryMaxDelay() {
        return retryMaxDelay;
    }

    public void setRetryMaxDelay(Duration retryMaxDelay) {
        this.retryMaxDelay = positive(retryMaxDelay, "retry-max-delay");
    }

    public Duration getStagedBytesRetention() {
        return stagedBytesRetention;
    }

    public void setStagedBytesRetention(Duration stagedBytesRetention) {
        if (stagedBytesRetention == null || stagedBytesRetention.isNegative()) {
            throw new IllegalArgumentException("staged-bytes-retention must not be negative");
        }
        this.stagedBytesRetention = stagedBytesRetention;
    }

    public long getMaxStagedBytesPerTenant() {
        return maxStagedBytesPerTenant;
    }

    public void setMaxStagedBytesPerTenant(long maxStagedBytesPerTenant) {
        this.maxStagedBytesPerTenant = maxStagedBytesPerTenant;
    }

    public Duration getCleanupInterval() {
        return cleanupInterval;
    }

    public void setCleanupInterval(Duration cleanupInterval) {
        this.cleanupInterval = positive(cleanupInterval, "cleanup-interval");
    }

    public Duration retryDelay(int attempt) {
        long multiplier = 1L << Math.min(Math.max(attempt - 1, 0), 20);
        Duration delay = retryInitialDelay.multipliedBy(multiplier);
        return delay.compareTo(retryMaxDelay) > 0 ? retryMaxDelay : delay;
    }

    private static Duration positive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }
}
