package com.semanticbase.ingestion.pipeline;

import com.semanticbase.cache.SemanticCache;
import com.semanticbase.ingestion.chunk.SpringAiChunker;
import com.semanticbase.ingestion.extract.ExtractedDocument;
import com.semanticbase.ingestion.extract.TikaExtractor;
import com.semanticbase.ingestion.pii.PiiRedactor;
import com.semanticbase.provider.ProviderResilience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class IngestionProcessor {

    private static final Logger log = LoggerFactory.getLogger(IngestionProcessor.class);
    private static final int VECTOR_BATCH_SIZE = 100;

    private final TikaExtractor extractor;
    private final PiiRedactor redactor;
    private final SpringAiChunker chunker;
    private final VectorStore vectorStore;
    private final SemanticCache cache;
    private final IngestionJobRepository jobs;
    private final TransactionTemplate transactions;
    private final ProviderResilience providers;

    public IngestionProcessor(TikaExtractor extractor,
                              PiiRedactor redactor,
                              SpringAiChunker chunker,
                              VectorStore vectorStore,
                              SemanticCache cache,
                              IngestionJobRepository jobs,
                              TransactionTemplate transactions,
                              ProviderResilience providers) {
        this.extractor = extractor;
        this.redactor = redactor;
        this.chunker = chunker;
        this.vectorStore = vectorStore;
        this.cache = cache;
        this.jobs = jobs;
        this.transactions = transactions;
        this.providers = providers;
    }

    public int process(IngestionJobRepository.ClaimedJob claim) {
        ExtractedDocument extracted = extractor.extract(
                claim.bytes(), claim.contentType(), claim.sourceName());
        List<String> chunks = chunker.chunk(redactor.redact(extracted.text()));

        transactions.executeWithoutResult(status -> {
            jobs.assertCurrentClaim(claim);
            replaceChunks(claim, chunks);
            cache.purge(claim.tenantId());
            jobs.complete(claim);
        });

        log.info("Ingested document {} ({} chunks, attempt {})",
                claim.documentId(), chunks.size(), claim.attempt());
        return chunks.size();
    }

    private void replaceChunks(IngestionJobRepository.ClaimedJob claim, List<String> chunks) {
        FilterExpressionBuilder filter = new FilterExpressionBuilder();
        vectorStore.delete(filter.and(
                filter.eq("document_id", claim.documentId().toString()),
                filter.eq("tenant_id", claim.tenantId())
        ).build());

        for (int offset = 0; offset < chunks.size(); offset += VECTOR_BATCH_SIZE) {
            int end = Math.min(offset + VECTOR_BATCH_SIZE, chunks.size());
            List<Document> batch = new ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                batch.add(new Document(chunks.get(i), Map.of(
                        "document_id", claim.documentId().toString(),
                        "tenant_id", claim.tenantId(),
                        "chunk_index", i,
                        "source_name", claim.sourceName()
                )));
            }
            providers.embeddingWrite("embedding.ingest", () -> {
                vectorStore.add(batch);
                return null;
            });
        }
    }
}
