package com.semanticbase.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Set;

@ConfigurationProperties(prefix = "semanticbase.protection")
public class ProtectionProperties {

    private final Chat chat = new Chat();
    private final RateLimit rateLimit = new RateLimit();
    private final Upload upload = new Upload();
    private final Tika tika = new Tika();
    private final Provider provider = new Provider();
    private final Async async = new Async();

    public Chat getChat() { return chat; }
    public RateLimit getRateLimit() { return rateLimit; }
    public Upload getUpload() { return upload; }
    public Tika getTika() { return tika; }
    public Provider getProvider() { return provider; }
    public Async getAsync() { return async; }

    public static class Chat {
        private int maxQueryChars = 8_000;
        private int maxRequestBytes = 16 * 1024;
        private int maxTenantChars = 100;
        private int maxUserChars = 200;
        public int getMaxQueryChars() { return maxQueryChars; }
        public void setMaxQueryChars(int value) { this.maxQueryChars = value; }
        public int getMaxRequestBytes() { return maxRequestBytes; }
        public void setMaxRequestBytes(int value) { this.maxRequestBytes = value; }
        public int getMaxTenantChars() { return maxTenantChars; }
        public void setMaxTenantChars(int value) { this.maxTenantChars = value; }
        public int getMaxUserChars() { return maxUserChars; }
        public void setMaxUserChars(int value) { this.maxUserChars = value; }
    }

    public static class RateLimit {
        private boolean enabled = true;
        private int tenantChatRequestsPerMinute = 60;
        private int userChatRequestsPerMinute = 20;
        private int tenantIngestRequestsPerMinute = 20;
        private int userIngestRequestsPerMinute = 5;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { this.enabled = value; }
        public int getTenantChatRequestsPerMinute() { return tenantChatRequestsPerMinute; }
        public void setTenantChatRequestsPerMinute(int value) { this.tenantChatRequestsPerMinute = value; }
        public int getUserChatRequestsPerMinute() { return userChatRequestsPerMinute; }
        public void setUserChatRequestsPerMinute(int value) { this.userChatRequestsPerMinute = value; }
        public int getTenantIngestRequestsPerMinute() { return tenantIngestRequestsPerMinute; }
        public void setTenantIngestRequestsPerMinute(int value) { this.tenantIngestRequestsPerMinute = value; }
        public int getUserIngestRequestsPerMinute() { return userIngestRequestsPerMinute; }
        public void setUserIngestRequestsPerMinute(int value) { this.userIngestRequestsPerMinute = value; }
    }

    public static class Upload {
        private long maxBytes = 25 * 1024 * 1024;
        private long maxArchiveExpandedBytes = 100 * 1024 * 1024;
        private int maxArchiveEntries = 10_000;
        private long maxArchiveEntryRatio = 100;
        private Set<String> allowedExtensions = Set.of(
                "txt", "md", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
                "odt", "ods", "odp", "csv", "html", "htm", "xml", "json",
                "java", "js", "ts", "py", "go", "rs", "c", "cpp", "h", "cs",
                "sql", "yaml", "yml", "properties", "rst");
        public long getMaxBytes() { return maxBytes; }
        public void setMaxBytes(long value) { this.maxBytes = value; }
        public long getMaxArchiveExpandedBytes() { return maxArchiveExpandedBytes; }
        public void setMaxArchiveExpandedBytes(long value) { this.maxArchiveExpandedBytes = value; }
        public int getMaxArchiveEntries() { return maxArchiveEntries; }
        public void setMaxArchiveEntries(int value) { this.maxArchiveEntries = value; }
        public long getMaxArchiveEntryRatio() { return maxArchiveEntryRatio; }
        public void setMaxArchiveEntryRatio(long value) { this.maxArchiveEntryRatio = value; }
        public Set<String> getAllowedExtensions() { return allowedExtensions; }
        public void setAllowedExtensions(Set<String> value) { this.allowedExtensions = value; }
    }

    public static class Tika {
        private int maxExtractedChars = 1_000_000;
        private Duration timeout = Duration.ofSeconds(30);
        private int maxDepth = 4;
        private int maxPackageEntryDepth = 2;
        private long maxCompressionRatio = 100;
        public int getMaxExtractedChars() { return maxExtractedChars; }
        public void setMaxExtractedChars(int value) { this.maxExtractedChars = value; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration value) { this.timeout = value; }
        public int getMaxDepth() { return maxDepth; }
        public void setMaxDepth(int value) { this.maxDepth = value; }
        public int getMaxPackageEntryDepth() { return maxPackageEntryDepth; }
        public void setMaxPackageEntryDepth(int value) { this.maxPackageEntryDepth = value; }
        public long getMaxCompressionRatio() { return maxCompressionRatio; }
        public void setMaxCompressionRatio(long value) { this.maxCompressionRatio = value; }
    }

    public static class Provider {
        private final Dependency chat = new Dependency(Duration.ofSeconds(30), 8, 2, 5,
                Duration.ofSeconds(30), Duration.ofMillis(250));
        private final Dependency embedding = new Dependency(Duration.ofSeconds(20), 4, 2, 5,
                Duration.ofSeconds(30), Duration.ofMillis(200));
        public Dependency getChat() { return chat; }
        public Dependency getEmbedding() { return embedding; }
    }

    public static class Dependency {
        private Duration timeout;
        private int maxConcurrent;
        private int maxAttempts;
        private int circuitFailureThreshold;
        private Duration circuitOpen;
        private Duration retryBackoff;

        public Dependency() {}

        Dependency(Duration timeout, int maxConcurrent, int maxAttempts,
                   int circuitFailureThreshold, Duration circuitOpen, Duration retryBackoff) {
            this.timeout = timeout;
            this.maxConcurrent = maxConcurrent;
            this.maxAttempts = maxAttempts;
            this.circuitFailureThreshold = circuitFailureThreshold;
            this.circuitOpen = circuitOpen;
            this.retryBackoff = retryBackoff;
        }

        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration value) { this.timeout = value; }
        public int getMaxConcurrent() { return maxConcurrent; }
        public void setMaxConcurrent(int value) { this.maxConcurrent = value; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int value) { this.maxAttempts = value; }
        public int getCircuitFailureThreshold() { return circuitFailureThreshold; }
        public void setCircuitFailureThreshold(int value) { this.circuitFailureThreshold = value; }
        public Duration getCircuitOpen() { return circuitOpen; }
        public void setCircuitOpen(Duration value) { this.circuitOpen = value; }
        public Duration getRetryBackoff() { return retryBackoff; }
        public void setRetryBackoff(Duration value) { this.retryBackoff = value; }
    }

    public static class Async {
        private int ingestionCoreThreads = 2;
        private int ingestionMaxThreads = 4;
        private int ingestionQueueCapacity = 50;
        public int getIngestionCoreThreads() { return ingestionCoreThreads; }
        public void setIngestionCoreThreads(int value) { this.ingestionCoreThreads = value; }
        public int getIngestionMaxThreads() { return ingestionMaxThreads; }
        public void setIngestionMaxThreads(int value) { this.ingestionMaxThreads = value; }
        public int getIngestionQueueCapacity() { return ingestionQueueCapacity; }
        public void setIngestionQueueCapacity(int value) { this.ingestionQueueCapacity = value; }
    }
}
