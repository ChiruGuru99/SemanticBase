package com.semanticbase.retrieval.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.semanticbase.cache.CachedAnswer;
import com.semanticbase.cache.SemanticCache;
import com.semanticbase.retrieval.RetrievalService;
import com.semanticbase.retrieval.RetrievedChunk;
import com.semanticbase.retrieval.api.dto.ChatRequest;
import com.semanticbase.retrieval.api.dto.Citation;
import com.semanticbase.retrieval.prompt.RagPromptBuilder;
import com.semanticbase.retrieval.prompt.RagPromptBuilder.Prompt;
import com.semanticbase.security.TenantResolver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.validation.Valid;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@RestController
@RequestMapping("/api")
public class ChatController {

    private final RetrievalService retrieval;
    private final RagPromptBuilder promptBuilder;
    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final SemanticCache cache;
    private final MeterRegistry meterRegistry;
    private final TenantResolver tenants;

    public ChatController(RetrievalService retrieval,
                          RagPromptBuilder promptBuilder,
                          ChatClient.Builder chatClientBuilder,
                          ObjectMapper objectMapper,
                          SemanticCache cache,
                          MeterRegistry meterRegistry,
                          TenantResolver tenants) {
        this.retrieval = retrieval;
        this.promptBuilder = promptBuilder;
        this.chatClient = chatClientBuilder.build();
        this.objectMapper = objectMapper;
        this.cache = cache;
        this.meterRegistry = meterRegistry;
        this.tenants = tenants;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chat(@Valid @RequestBody ChatRequest request) {
        String tenant = tenants.currentTenant();
        Timer.Sample chatSample = Timer.start(meterRegistry);

        return Mono.fromCallable(() -> {
                    long generation = cache.generation(tenant);
                    return new CacheRead(generation, cache.lookup(
                            tenant, generation, request.query()));
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(cached -> streamResponse(cached, request.query(), tenant, chatSample))
                .doOnError(err -> chatSample.stop(
                        meterRegistry.timer("semanticbase.chat.duration", "outcome", "error")));
    }

    private Flux<ServerSentEvent<String>> streamResponse(CacheRead cached,
                                                           String query,
                                                           String tenant,
                                                           Timer.Sample chatSample) {
        if (cached.answer().isPresent()) {
            CachedAnswer ans = cached.answer().orElseThrow();
            chatSample.stop(meterRegistry.timer("semanticbase.chat.duration", "outcome", "cache_hit"));
            return Flux.just(
                    sse("citations", toJson(ans.citations() == null ? List.of() : ans.citations())),
                    sse("delta", ans.answer()),
                    sse("done", "")
            );
        }

        return retrieval.retrieveAsync(query, tenant)
                .flatMapMany(chunks -> {
                    meterRegistry.summary("semanticbase.retrieval.results").record(chunks.size());
                    if (chunks.isEmpty()) {
                        chatSample.stop(meterRegistry.timer(
                                "semanticbase.chat.duration", "outcome", "no_context"));
                        return Flux.just(
                                sse("citations", "[]"),
                                sse("delta", "I don't know based on the available documents."),
                                sse("done", "")
                        );
                    }
                    return streamLiveAnswer(query, tenant, cached.generation(), chunks, chatSample);
                });
    }

    private Flux<ServerSentEvent<String>> streamLiveAnswer(String query,
                                                            String tenant,
                                                            long cacheGeneration,
                                                            List<RetrievedChunk> chunks,
                                                            Timer.Sample chatSample) {
        List<Citation> citations = renderCitations(chunks);
        Prompt prompt = promptBuilder.build(query, chunks);
        StringBuilder fullAnswer = new StringBuilder();

        Flux<ServerSentEvent<String>> citationEvent =
                Flux.just(sse("citations", toJson(citations)));
        Flux<ServerSentEvent<String>> tokens = chatClient.prompt()
                .system(prompt.system())
                .user(prompt.user())
                .stream()
                .content()
                .doOnNext(t -> { if (t != null) fullAnswer.append(t); })
                .map(t -> sse("delta", t));
        Mono<ServerSentEvent<String>> doneEvent = Mono.fromRunnable(() -> {
                    String answer = fullAnswer.toString();
                    if (!answer.isBlank()) {
                        cache.store(tenant, cacheGeneration, query, answer, citations);
                    }
                    chatSample.stop(meterRegistry.timer(
                            "semanticbase.chat.duration", "outcome", "live"));
                })
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(sse("done", ""));

        return Flux.concat(citationEvent, tokens, doneEvent);
    }

    private List<Citation> renderCitations(List<RetrievedChunk> chunks) {
        List<Citation> out = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            out.add(Citation.of(i + 1, chunks.get(i)));
        }
        return out;
    }

    private static ServerSentEvent<String> sse(String event, String data) {
        return ServerSentEvent.<String>builder(data).event(event).build();
    }

    private record CacheRead(long generation, Optional<CachedAnswer> answer) {}

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }
}
