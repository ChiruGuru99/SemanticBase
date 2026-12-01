package com.semanticbase.retrieval.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.semanticbase.cache.CachedAnswer;
import com.semanticbase.cache.SemanticCache;
import com.semanticbase.cache.TenantCacheGenerationRepository;
import com.semanticbase.protection.InputValidator;
import com.semanticbase.protection.RateLimiter;
import com.semanticbase.provider.ProviderCallException;
import com.semanticbase.provider.ProviderResilience;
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
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.Disposable;
import reactor.core.publisher.ConnectableFlux;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api")
public class ChatController {

    private final RetrievalService retrieval;
    private final RagPromptBuilder promptBuilder;
    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final SemanticCache cache;
    private final TenantCacheGenerationRepository cacheGenerations;
    private final MeterRegistry meterRegistry;
    private final TenantResolver tenants;
    private final ProviderResilience providerResilience;
    private final RateLimiter rateLimiter;
    private final InputValidator inputValidator;

    public ChatController(RetrievalService retrieval,
                          RagPromptBuilder promptBuilder,
                          ChatClient.Builder chatClientBuilder,
                          ObjectMapper objectMapper,
                          SemanticCache cache,
                          TenantCacheGenerationRepository cacheGenerations,
                          MeterRegistry meterRegistry,
                          TenantResolver tenants,
                          ProviderResilience providerResilience,
                          RateLimiter rateLimiter,
                          InputValidator inputValidator) {
        this.retrieval = retrieval;
        this.promptBuilder = promptBuilder;
        this.chatClient = chatClientBuilder.build();
        this.objectMapper = objectMapper;
        this.cache = cache;
        this.cacheGenerations = cacheGenerations;
        this.meterRegistry = meterRegistry;
        this.tenants = tenants;
        this.providerResilience = providerResilience;
        this.rateLimiter = rateLimiter;
        this.inputValidator = inputValidator;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<ResponseEntity<Flux<ServerSentEvent<String>>>> chat(
            @Valid @RequestBody ChatRequest request) {
        String tenant = tenants.currentTenant();
        String user = inputValidator.user(tenants.currentUser());
        String query = inputValidator.query(request.query());
        rateLimiter.checkChat(tenant, user);
        Timer.Sample chatSample = Timer.start(meterRegistry);

        return Mono.fromCallable(() -> {
                    long generation = cacheGenerations.current(tenant);
                    return new CacheRead(
                            generation, cache.lookup(tenant, generation, query));
                })
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(cached -> streamResponse(cached, query, tenant, chatSample))
                .doOnError(error -> chatSample.stop(
                        meterRegistry.timer(
                                "semanticbase.chat.duration", "outcome", "error")));
    }

    private Mono<ResponseEntity<Flux<ServerSentEvent<String>>>> streamResponse(
            CacheRead cached, String query, String tenant, Timer.Sample chatSample) {
        if (cached.answer().isPresent()) {
            CachedAnswer answer = cached.answer().orElseThrow();
            chatSample.stop(meterRegistry.timer(
                    "semanticbase.chat.duration", "outcome", "cache_hit"));
            Flux<ServerSentEvent<String>> events = Flux.just(
                    sse("citations", toJson(
                            answer.citations() == null ? List.of() : answer.citations())),
                    sse("delta", answer.answer()),
                    sse("done", "")
            );
            return Mono.just(eventStream(events));
        }

        return retrieval.retrieveAsync(query, tenant)
                .flatMap(chunks -> {
                    meterRegistry.summary("semanticbase.retrieval.results")
                            .record(chunks.size());
                    if (chunks.isEmpty()) {
                        chatSample.stop(meterRegistry.timer(
                                "semanticbase.chat.duration", "outcome", "no_context"));
                        return Mono.just(eventStream(Flux.just(
                                sse("citations", "[]"),
                                sse("delta",
                                        "I don't know based on the available documents."),
                                sse("done", "")
                        )));
                    }
                    return streamLiveAnswer(
                            query, tenant, cached.generation(), chunks, chatSample);
                });
    }

    private Mono<ResponseEntity<Flux<ServerSentEvent<String>>>> streamLiveAnswer(
            String query,
            String tenant,
            long cacheGeneration,
            List<RetrievedChunk> chunks,
            Timer.Sample chatSample) {
        List<Citation> citations = renderCitations(chunks);
        Prompt prompt = promptBuilder.build(query, chunks);
        StringBuilder fullAnswer = new StringBuilder();
        Flux<ServerSentEvent<String>> citationEvent =
                Flux.just(sse("citations", toJson(citations)));

        ConnectableFlux<String> providerStream = providerResilience
                .chat("chat.completion", () -> chatClient.prompt()
                        .system(prompt.system())
                        .user(prompt.user())
                        .stream()
                        .content())
                .doOnNext(token -> {
                    if (token != null) {
                        fullAnswer.append(token);
                    }
                })
                .replay();
        Disposable connection = providerStream.connect();

        return providerStream.next()
                .switchIfEmpty(Mono.error(new ProviderCallException(
                        "chat", "chat.completion", false)))
                .map(first -> eventStream(toResponseEvents(
                        providerStream, first, citationEvent, fullAnswer,
                        query, tenant, cacheGeneration, citations, chatSample)))
                .doOnError(ignored -> connection.dispose());
    }

    private Flux<ServerSentEvent<String>> toResponseEvents(
            Flux<String> providerStream,
            String first,
            Flux<ServerSentEvent<String>> citationEvent,
            StringBuilder fullAnswer,
            String query,
            String tenant,
            long cacheGeneration,
            List<Citation> citations,
            Timer.Sample chatSample) {
        Flux<ServerSentEvent<String>> tokens = Flux.concat(
                        Mono.just(first), providerStream.skip(1))
                .map(token -> sse("delta", token));
        Mono<ServerSentEvent<String>> doneEvent = Mono.fromSupplier(() -> {
                    String answer = fullAnswer.toString();
                    if (answer.isBlank()) {
                        throw new IllegalStateException(
                                "Chat provider returned an empty answer");
                    }
                    cache.store(
                            tenant, cacheGeneration, query, answer, citations);
                    chatSample.stop(meterRegistry.timer(
                            "semanticbase.chat.duration", "outcome", "live"));
                    return sse("done", "");
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(Exception.class, error -> new IllegalStateException(
                        "Could not finalize chat response", error));

        return Flux.concat(citationEvent, tokens, doneEvent)
                .onErrorResume(error -> {
                    meterRegistry.counter(
                            "semanticbase.chat.failures",
                            "type", error.getClass().getSimpleName()).increment();
                    chatSample.stop(meterRegistry.timer(
                            "semanticbase.chat.duration",
                            "outcome", "provider_error"));
                    return Flux.just(sse("error", toJson(Map.of(
                            "code", "provider_unavailable",
                            "message",
                            "Answer generation is temporarily unavailable; retry later"))));
                });
    }

    private static ResponseEntity<Flux<ServerSentEvent<String>>> eventStream(
            Flux<ServerSentEvent<String>> events) {
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(events);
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

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize chat response", e);
        }
    }

    private record CacheRead(long generation, Optional<CachedAnswer> answer) {}
}
