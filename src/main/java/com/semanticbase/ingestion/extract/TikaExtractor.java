package com.semanticbase.ingestion.extract;

import org.apache.tika.Tika;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

@Component
public class TikaExtractor {

    private final Tika tika = new Tika();

    public ExtractedDocument extract(byte[] bytes, String contentType, String sourceName) {
        return parse(new ByteArrayInputStream(bytes), contentType, sourceName);
    }

    public ExtractedDocument extract(Path path, String contentType, String sourceName) {
        try (InputStream input = Files.newInputStream(path)) {
            return parse(input, contentType, sourceName);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read upload " + sourceName, e);
        }
    }

    private ExtractedDocument parse(InputStream input, String contentType, String sourceName) {
        Metadata metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, sourceName);
        try {
            return new ExtractedDocument(
                    tika.parseToString(input, metadata, -1), contentType, sourceName);
        } catch (IOException | TikaException e) {
            throw new IllegalStateException("Could not extract " + sourceName, e);
        }
    }
}
