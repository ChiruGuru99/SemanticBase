package com.semanticbase.retrieval.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.semanticbase.api.ApiExceptionHandler;
import com.semanticbase.cache.SemanticCache;
import com.semanticbase.cache.TenantCacheGenerationRepository;
import com.semanticbase.config.ProtectionProperties;
import com.semanticbase.protection.InputValidator;
import com.semanticbase.protection.RateLimiter;
import com.semanticbase.provider.ProviderCallException;
import com.semanticbase.provider.ProviderResilience;
import com.semanticbase.retrieval.RetrievalService;
import com.semanticbase.retrieval.prompt.RagPromptBuilder;
import com.semanticbase.security.TenantResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChatControllerIntegrationTest {

    @Test
    void returnsUsefulValidationAndRateLimitResponses() throws Exception {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getRateLimit().setUserChatRequestsPerMinute(1);
        properties.getRateLimit().setTenantChatRequestsPerMinute(10);
        SemanticCache cache = mock(SemanticCache.class);
        RetrievalService retrieval = mock(RetrievalService.class);
        when(cache.lookup(anyString(), anyLong(), anyString())).thenReturn(Optional.empty());
        when(retrieval.retrieveAsync(anyString(), anyString())).thenReturn(Mono.just(List.of()));
        MockMvc mvc = mvc(properties, cache, retrieval);

        mvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"allowed\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"again\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "60"))
                .andExpect(jsonPath("$.code").value("rate_limited"));
        mvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + "x".repeat(8_001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("request_rejected"));
    }

    @Test
    void mapsProviderFailuresBeforeStreamingTo503() throws Exception {
        ProtectionProperties properties = new ProtectionProperties();
        SemanticCache cache = mock(SemanticCache.class);
        RetrievalService retrieval = mock(RetrievalService.class);
        when(cache.lookup(anyString(), anyLong(), anyString())).thenReturn(Optional.empty());
        when(retrieval.retrieveAsync(anyString(), anyString()))
                .thenReturn(Mono.error(new ProviderCallException("embedding", "search", false)));
        MockMvc mvc = mvc(properties, cache, retrieval);

        MvcResult pending = mvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"question\"}"))
                .andReturn();
        mvc.perform(asyncDispatch(pending))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "5"))
                .andExpect(jsonPath("$.code").value("provider_unavailable"));
    }

    private static MockMvc mvc(ProtectionProperties properties, SemanticCache cache,
                               RetrievalService retrieval) {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(mock(ChatClient.class));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        TenantResolver tenants = mock(TenantResolver.class);
        TenantCacheGenerationRepository cacheGenerations =
                mock(TenantCacheGenerationRepository.class);
        when(tenants.currentTenant()).thenReturn("tenant");
        when(tenants.currentUser()).thenReturn("user");
        ChatController controller = new ChatController(
                retrieval, mock(RagPromptBuilder.class), builder, new ObjectMapper(), cache,
                cacheGenerations, metrics,
                tenants,
                new ProviderResilience(properties, metrics),
                new RateLimiter(properties, metrics), new InputValidator(properties));
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }
}
