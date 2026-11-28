package com.semanticbase.retrieval;

import com.semanticbase.retrieval.hybrid.RrfFusion;
import com.semanticbase.retrieval.lexical.LexicalSearcher;
import com.semanticbase.retrieval.rerank.NoOpReranker;
import com.semanticbase.retrieval.vector.VectorSearcher;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RetrievalServiceTest {

    @Test
    void runsVectorAndLexicalSearchesConcurrently() throws Exception {
        VectorSearcher vector = mock(VectorSearcher.class);
        LexicalSearcher lexical = mock(LexicalSearcher.class);
        CountDownLatch bothStarted = new CountDownLatch(2);
        RetrievedChunk chunk = new RetrievedChunk(
                UUID.randomUUID(), "content", "document", "source.txt", 0, 1d);

        when(vector.search(anyString(), anyString(), anyInt())).thenAnswer(invocation -> {
            bothStarted.countDown();
            assertThat(bothStarted.await(1, TimeUnit.SECONDS)).isTrue();
            return List.of(chunk);
        });
        when(lexical.search(anyString(), anyString(), anyInt())).thenAnswer(invocation -> {
            bothStarted.countDown();
            assertThat(bothStarted.await(1, TimeUnit.SECONDS)).isTrue();
            return List.of(chunk);
        });
        RetrievalService retrieval = new RetrievalService(
                vector, lexical, new RrfFusion(), new NoOpReranker());

        List<RetrievedChunk> result = retrieval.retrieveAsync("question", "tenant")
                .block(Duration.ofSeconds(2));

        assertThat(result).hasSize(1);
        assertThat(result.get(0).id()).isEqualTo(chunk.id());
    }
}
