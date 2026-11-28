package com.semanticbase.ingestion.extract;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class TikaExtractorTest {

    @Test
    void extractsTextFromByteArrayWithoutTruncatingAtTikaDefault() {
        String text = "a".repeat(100_100);

        ExtractedDocument result = new TikaExtractor()
                .extract(text.getBytes(StandardCharsets.UTF_8), "text/plain", "large.txt");

        assertThat(result.text().length()).isGreaterThanOrEqualTo(text.length());
        assertThat(result.text().stripTrailing()).endsWith(text.substring(text.length() - 10));
    }

    @Test
    void extractsTextFromStagedFile() throws Exception {
        Path file = Files.createTempFile("semanticbase-extractor-", ".txt");
        try {
            Files.writeString(file, "document body");

            ExtractedDocument result = new TikaExtractor()
                    .extract(file, "text/plain", "document.txt");

            assertThat(result.text()).contains("document body");
            assertThat(result.sourceName()).isEqualTo("document.txt");
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
