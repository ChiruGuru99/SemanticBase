package com.semanticbase.ingestion.extract;

import com.semanticbase.config.ProtectionProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void rejectsTextThatExceedsConfiguredExtractionLimit() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getTika().setMaxExtractedChars(20);

        assertThatThrownBy(() -> new TikaExtractor(properties)
                .extract("a".repeat(100).getBytes(StandardCharsets.UTF_8),
                        "text/plain", "too-large.txt"))
                .isInstanceOf(TikaExtractionException.class)
                .hasMessageContaining("safely extract");
    }
}
