package com.semanticbase.security;

import com.semanticbase.cache.CachedAnswer;
import com.semanticbase.cache.SemanticCache;
import com.semanticbase.cache.TenantCacheGenerationRepository;
import com.semanticbase.cache.api.CacheController;
import com.semanticbase.ingestion.api.IngestController;
import com.semanticbase.ingestion.api.UploadPolicy;
import com.semanticbase.ingestion.domain.IngestionStatus;
import com.semanticbase.ingestion.pipeline.DocumentRepository;
import com.semanticbase.ingestion.pipeline.IngestionService;
import com.semanticbase.retrieval.RetrievalService;
import com.semanticbase.retrieval.api.ChatController;
import com.semanticbase.retrieval.prompt.RagPromptBuilder;
import com.semanticbase.protection.InputValidator;
import com.semanticbase.protection.RateLimiter;
import com.semanticbase.provider.ProviderResilience;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        IngestController.class,
        CacheController.class,
        ChatController.class,
        SecurityAndTenantIsolationTest.SecurityProbeController.class
})
@Import({
        SecurityConfig.class,
        TenantResolver.class,
        SecurityAndTenantIsolationTest.MetricsConfig.class,
        SecurityAndTenantIsolationTest.SecurityProbeController.class
})
@TestPropertySource(properties = {
        "spring.cloud.config.enabled=false",
        "semanticbase.security.enabled=true",
        "semanticbase.security.audience=semanticbase-api",
        "semanticbase.security.issuer-uri=https://issuer.example",
        "semanticbase.security.jwk-set-uri=https://issuer.example/jwks",
        "semanticbase.security.tenant-claim=tenant_id"
})
class SecurityAndTenantIsolationTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private IngestionService ingestion;
    @MockitoBean
    private DocumentRepository documents;
    @MockitoBean
    private SemanticCache cache;
    @MockitoBean
    private TenantCacheGenerationRepository cacheGenerations;
    @MockitoBean
    private RetrievalService retrieval;
    @MockitoBean
    private RagPromptBuilder promptBuilder;
    @MockitoBean
    private ChatClient.Builder chatClientBuilder;
    @MockitoBean
    private UploadPolicy uploadPolicy;
    @MockitoBean
    private RateLimiter rateLimiter;
    @MockitoBean
    private InputValidator inputValidator;
    @MockitoBean
    private ProviderResilience providerResilience;

    @BeforeEach
    void configureProtectionMocks() throws Exception {
        when(inputValidator.user(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(inputValidator.query(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(uploadPolicy.validate(any(), any(Path.class))).thenReturn("text/plain");
    }

    @Test
    void rejectsUnauthenticatedApiRequests() throws Exception {
        mvc.perform(get("/api/documents")).andExpect(status().isUnauthorized());
    }

    @Test
    void listUsesAuthenticatedTenantInsteadOfRequestParameter() throws Exception {
        when(documents.findRecent("tenant-a", 50)).thenReturn(List.of());

        mvc.perform(get("/api/documents")
                        .queryParam("tenantId", "tenant-b")
                        .with(jwt().jwt(token -> token.claim("tenant_id", "tenant-a"))))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(documents).findRecent("tenant-a", 50);
    }

    @Test
    void anotherTenantsDocumentIdReturnsNotFound() throws Exception {
        UUID id = UUID.randomUUID();
        when(documents.findByTenantAndId("tenant-a", id)).thenReturn(Optional.empty());

        mvc.perform(get("/api/documents/{id}", id)
                        .with(jwt().jwt(token -> token.claim("tenant_id", "tenant-a"))))
                .andExpect(status().isNotFound());

        verify(documents).findByTenantAndId("tenant-a", id);
    }

    @Test
    void ingestUsesAuthenticatedTenantInsteadOfRequestParameter() throws Exception {
        UUID id = UUID.randomUUID();
        when(ingestion.submit(any(Path.class), any(), any(), any()))
                .thenReturn(new IngestionService.IngestResult(id, IngestionStatus.PENDING, false));
        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.txt", "text/plain", "notes".getBytes());

        mvc.perform(multipart("/api/ingest")
                        .file(file)
                        .param("tenantId", "tenant-b")
                        .with(jwt().jwt(token -> token.claim("tenant_id", "tenant-a"))))
                .andExpect(status().isAccepted());

        verify(ingestion).submit(any(Path.class), org.mockito.ArgumentMatchers.eq("text/plain"),
                org.mockito.ArgumentMatchers.eq("notes.txt"),
                org.mockito.ArgumentMatchers.eq("tenant-a"));
    }

    @Test
    void chatIgnoresTenantInJsonAndUsesAuthenticatedTenant() throws Exception {
        when(cacheGenerations.current("tenant-a")).thenReturn(0L);
        when(cache.lookup("tenant-a", 0L, "question")).thenReturn(Optional.of(
                new CachedAnswer("answer", List.of(), CachedAnswer.Tier.EXACT)));

        var result = mvc.perform(post("/api/chat")
                        .contentType("application/json")
                        .content("""
                                {"query":"question","tenantId":"tenant-b"}
                                """)
                        .with(jwt().jwt(token -> token.claim("tenant_id", "tenant-a"))))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        verify(cache).lookup("tenant-a", 0L, "question");
    }

    @Test
    void cachePurgeIsLimitedToAuthenticatedTenant() throws Exception {
        when(cache.purge("tenant-a")).thenReturn(3L);

        mvc.perform(delete("/api/cache")
                        .queryParam("tenantId", "tenant-b")
                        .with(jwt().jwt(token -> token.claim("tenant_id", "tenant-a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenantId").value("tenant-a"))
                .andExpect(jsonPath("$.deleted").value(3));

        verify(cache).purge("tenant-a");
        verify(cacheGenerations).advance("tenant-a");
    }

    @Test
    void missingTenantClaimIsForbidden() throws Exception {
        mvc.perform(get("/api/documents").with(jwt()))
                .andExpect(status().isForbidden());
    }

    @Test
    void healthIsPublicButMonitoringRequiresConfiguredAuthority() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus")
                        .with(jwt().authorities(new SimpleGrantedAuthority("SCOPE_monitoring.read"))))
                .andExpect(status().isOk());
    }

    @RestController
    static class SecurityProbeController {

        @GetMapping("/actuator/health")
        String health() {
            return "UP";
        }

        @GetMapping("/actuator/prometheus")
        String prometheus() {
            return "metrics";
        }
    }

    @TestConfiguration
    static class MetricsConfig {

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }
}
