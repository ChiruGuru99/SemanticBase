package com.semanticbase.ingestion.pipeline;

import com.semanticbase.cache.SemanticCache;
import com.semanticbase.cache.TenantCacheGenerationRepository;
import com.semanticbase.ingestion.chunk.SpringAiChunker;
import com.semanticbase.ingestion.extract.ExtractedDocument;
import com.semanticbase.ingestion.extract.TikaExtractor;
import com.semanticbase.ingestion.pii.PiiRedactor;
import com.semanticbase.provider.ProviderResilience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.ArrayList;

@Service
public class IngestionProcessor {

    private static final Logger log = LoggerFactory.getLogger(IngestionProcessor.class);
    private static final int EMBEDDING_BATCH_SIZE = 100;
    private final TikaExtractor extractor;
    private final PiiRedactor redactor;
    private final SpringAiChunker chunker;
    private final SemanticCache cache;
    private final IngestionJobRepository jobs;
    private final IngestionChunkRepository chunksRepository;
    private final TransactionTemplate transactions;
    private final TenantCacheGenerationRepository cacheGenerations;
    private final EmbeddingModel embeddingModel;
    private final ProviderResilience providers;

    public IngestionProcessor(TikaExtractor extractor,
                              PiiRedactor redactor,
                              SpringAiChunker chunker,
                              SemanticCache cache,
                              IngestionJobRepository jobs,
                              IngestionChunkRepository chunksRepository,
                              TransactionTemplate transactions,
                              TenantCacheGenerationRepository cacheGenerations,
                              EmbeddingModel embeddingModel,
                              ProviderResilience providers) {
        this.extractor = extractor;
        this.redactor = redactor;
        this.chunker = chunker;
        this.cache = cache;
        this.jobs = jobs;
        this.chunksRepository = chunksRepository;
        this.transactions = transactions;
        this.cacheGenerations = cacheGenerations;
        this.embeddingModel = embeddingModel;
        this.providers = providers;
    }

    public int process(IngestionJobRepository.ClaimedJob claim) {
        ExtractedDocument extracted = extractor.extract(
                claim.bytes(), claim.contentType(), claim.sourceName());
        List<String> chunks = chunker.chunk(redactor.redact(extracted.text()));

        List<float[]> embeddings = new ArrayList<>(chunks.size());
        for (int offset = 0; offset < chunks.size(); offset += EMBEDDING_BATCH_SIZE) {
            int end = Math.min(offset + EMBEDDING_BATCH_SIZE, chunks.size());
            List<String> batch = chunks.subList(offset, end);
            embeddings.addAll(providers.embedding(
                    "embedding.ingest",
                    () -> embeddingModel.embed(batch)));
        }

        transactions.executeWithoutResult(status -> {
            jobs.assertCurrentClaim(claim);
            chunksRepository.replace(claim, chunks, embeddings);
            cacheGenerations.advance(claim.tenantId());
            jobs.complete(claim);
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            try {
                                cache.purge(claim.tenantId());
                            } catch (RuntimeException e) {
                                log.warn("Cache cleanup failed after ingesting document {}; "
                                        + "the advanced generation prevents stale reads",
                                        claim.documentId(), e);
                            }
                        }
                    });
        });

        log.info("Ingested document {} ({} chunks, attempt {})",
                claim.documentId(), chunks.size(), claim.attempt());
        return chunks.size();
    }

}
