package com.semanticbase.ingestion.extract;

import com.semanticbase.config.ProtectionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.AutoDetectParserConfig;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.apache.tika.sax.ContentHandlerDecorator;
import org.apache.tika.sax.SecureContentHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.xml.sax.SAXException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class TikaExtractor {

    private static final EmbeddedDocumentExtractor REJECT_EMBEDDED =
            new EmbeddedDocumentExtractor() {
                @Override
                public boolean shouldParseEmbedded(Metadata metadata) {
                    return false;
                }

                @Override
                public void parseEmbedded(InputStream stream, org.xml.sax.ContentHandler handler,
                                          Metadata metadata, boolean outputHtml)
                        throws SAXException, IOException {
                    throw new SAXException("Embedded documents are not permitted");
                }
            };

    private final ProtectionProperties.Tika limits;
    private final AutoDetectParser parser;
    private final ThreadPoolExecutor executor;
    private final MeterRegistry metrics;

    public TikaExtractor() {
        this(new ProtectionProperties(), new SimpleMeterRegistry());
    }

    public TikaExtractor(ProtectionProperties properties) {
        this(properties, new SimpleMeterRegistry());
    }

    @Autowired
    public TikaExtractor(ProtectionProperties properties, MeterRegistry metrics) {
        this.limits = properties.getTika();
        this.metrics = metrics;
        AutoDetectParserConfig config = new AutoDetectParserConfig();
        config.setOutputThreshold(limits.getMaxExtractedChars());
        config.setMaximumCompressionRatio(limits.getMaxCompressionRatio());
        config.setMaximumDepth(limits.getMaxDepth());
        config.setMaximumPackageEntryDepth(limits.getMaxPackageEntryDepth());
        config.setEmbeddedDocumentExtractorFactory((metadata, context) -> REJECT_EMBEDDED);
        this.parser = new AutoDetectParser();
        this.parser.setAutoDetectParserConfig(config);

        AtomicInteger sequence = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(
                1, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(20),
                task -> {
                    Thread thread = new Thread(task, "tika-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    public ExtractedDocument extract(byte[] bytes, String contentType, String sourceName) {
        return parse(() -> new ByteArrayInputStream(bytes), contentType, sourceName);
    }

    public ExtractedDocument extract(Path path, String contentType, String sourceName) {
        return parse(() -> Files.newInputStream(path), contentType, sourceName);
    }

    public String detect(Path path) throws IOException {
        org.apache.tika.Tika detector = new org.apache.tika.Tika();
        return detector.detect(path).toLowerCase();
    }

    private ExtractedDocument parse(CheckedInputSupplier inputSupplier,
                                    String contentType, String sourceName) {
        Timer.Sample timer = Timer.start(metrics);
        Future<String> future = null;
        try {
            future = executor.submit(() -> parseNow(inputSupplier, sourceName));
            ExtractedDocument result = new ExtractedDocument(
                    future.get(limits.getTimeout().toMillis(), TimeUnit.MILLISECONDS),
                    contentType, sourceName);
            outcome(timer, "success");
            return result;
        } catch (TimeoutException e) {
            if (future != null) future.cancel(true);
            outcome(timer, "timeout");
            throw new TikaExtractionException(
                    "Document extraction timed out after " + limits.getTimeout().toSeconds() + " seconds", e);
        } catch (InterruptedException e) {
            if (future != null) future.cancel(true);
            Thread.currentThread().interrupt();
            outcome(timer, "interrupted");
            throw new TikaExtractionException("Document extraction was interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            outcome(timer, "failure");
            throw new TikaExtractionException("Could not safely extract " + sourceName, cause);
        } catch (RejectedExecutionException e) {
            outcome(timer, "rejected");
            throw new TikaExtractionException("Document extraction capacity is exhausted", e);
        }
    }

    private String parseNow(CheckedInputSupplier inputSupplier, String sourceName) throws Exception {
        Metadata metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, sourceName);
        try (InputStream raw = inputSupplier.open();
             TikaInputStream input = TikaInputStream.get(raw)) {
            BodyContentHandler body = new BodyContentHandler(limits.getMaxExtractedChars());
            SecureContentHandler secure = new SecureContentHandler(body, input);
            secure.setOutputThreshold(limits.getMaxExtractedChars());
            secure.setMaximumCompressionRatio(limits.getMaxCompressionRatio());
            secure.setMaximumDepth(limits.getMaxDepth());
            secure.setMaximumPackageEntryDepth(limits.getMaxPackageEntryDepth());
            parser.parse(input, new InterruptibleHandler(secure), metadata, new ParseContext());
            return body.toString();
        }
    }

    private void outcome(Timer.Sample sample, String outcome) {
        sample.stop(metrics.timer("semanticbase.tika.duration", "outcome", outcome));
        metrics.counter("semanticbase.tika.parses", "outcome", outcome).increment();
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

    @FunctionalInterface
    private interface CheckedInputSupplier {
        InputStream open() throws IOException;
    }

    private static final class InterruptibleHandler extends ContentHandlerDecorator {
        private InterruptibleHandler(org.xml.sax.ContentHandler delegate) {
            super(delegate);
        }

        @Override
        public void characters(char[] chars, int start, int length) throws SAXException {
            checkInterrupted();
            super.characters(chars, start, length);
        }

        @Override
        public void startElement(String uri, String localName, String name,
                                 org.xml.sax.Attributes attributes) throws SAXException {
            checkInterrupted();
            super.startElement(uri, localName, name, attributes);
        }

        private static void checkInterrupted() throws SAXException {
            if (Thread.currentThread().isInterrupted()) {
                throw new SAXException("Extraction timed out");
            }
        }
    }
}
