package com.semanticbase.ingestion.api;

import com.semanticbase.config.ProtectionProperties;
import com.semanticbase.ingestion.extract.TikaExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UploadPolicyTest {
    @TempDir Path temp;

    @Test
    void acceptsAConsistentAllowedUpload() throws Exception {
        byte[] bytes = "safe document".getBytes(StandardCharsets.UTF_8);
        Path staged = Files.write(temp.resolve("upload"), bytes);
        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.txt", "text/plain", bytes);

        assertThat(new UploadPolicy(new ProtectionProperties(), new TikaExtractor()).validate(file, staged))
                .isEqualTo("text/plain");
    }

    @Test
    void rejectsExtensionAndContentMismatch() throws Exception {
        byte[] bytes = "not really a pdf".getBytes(StandardCharsets.UTF_8);
        Path staged = Files.write(temp.resolve("upload"), bytes);
        MockMultipartFile file = new MockMultipartFile(
                "file", "document.pdf", "application/pdf", bytes);

        assertThatThrownBy(() -> new UploadPolicy(
                new ProtectionProperties(), new TikaExtractor()).validate(file, staged))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(error -> ((ResponseStatusException) error).getStatusCode().value())
                .isEqualTo(400);
    }

    @Test
    void rejectsUploadsOverTheConfiguredByteLimit() throws Exception {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getUpload().setMaxBytes(3);
        byte[] bytes = "1234".getBytes(StandardCharsets.UTF_8);
        Path staged = Files.write(temp.resolve("upload"), bytes);
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain", bytes);

        assertThatThrownBy(() -> new UploadPolicy(properties, new TikaExtractor()).validate(file, staged))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(error -> ((ResponseStatusException) error).getStatusCode().value())
                .isEqualTo(413);
    }

    @Test
    void rejectsArchiveExpansionBeyondRatioAndExpandedByteLimits() throws Exception {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getUpload().setMaxArchiveEntryRatio(2);
        Path staged = temp.resolve("archive.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(staged))) {
            zip.putNextEntry(new ZipEntry("document.xml"));
            zip.write("a".repeat(10_000).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        assertThatThrownBy(() -> new UploadPolicy(properties, new TikaExtractor())
                .validateArchive(staged))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(error -> ((ResponseStatusException) error).getStatusCode().value())
                .isEqualTo(422);
    }
}
