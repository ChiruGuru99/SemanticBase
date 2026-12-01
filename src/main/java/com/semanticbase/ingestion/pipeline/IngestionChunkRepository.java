package com.semanticbase.ingestion.pipeline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pgvector.PGvector;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class IngestionChunkRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public IngestionChunkRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void replace(IngestionJobRepository.ClaimedJob claim,
                        List<String> chunks,
                        List<float[]> embeddings) {
        if (chunks.size() != embeddings.size()) {
            throw new IllegalArgumentException("Chunk and embedding counts differ");
        }

        jdbc.update("""
                        DELETE FROM chunks
                        WHERE metadata->>'tenant_id' = ?
                          AND metadata->>'document_id' = ?
                        """,
                claim.tenantId(), claim.documentId().toString());

        List<ChunkRow> rows = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> metadata = Map.of(
                    "document_id", claim.documentId().toString(),
                    "tenant_id", claim.tenantId(),
                    "chunk_index", i,
                    "source_name", claim.sourceName());
            rows.add(new ChunkRow(
                    UUID.randomUUID(),
                    chunks.get(i),
                    serialize(metadata),
                    embeddings.get(i)));
        }

        if (!rows.isEmpty()) {
            jdbc.batchUpdate("""
                            INSERT INTO chunks (id, content, metadata, embedding)
                            VALUES (?, ?, ?::jsonb, ?)
                            """,
                    rows,
                    100,
                    (statement, row) -> {
                        statement.setObject(1, row.id());
                        statement.setString(2, row.content());
                        statement.setString(3, row.metadata());
                        statement.setObject(4, new PGvector(row.embedding()));
                    });
        }
    }

    private String serialize(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize chunk metadata", e);
        }
    }

    private record ChunkRow(UUID id, String content, String metadata, float[] embedding) {}
}
