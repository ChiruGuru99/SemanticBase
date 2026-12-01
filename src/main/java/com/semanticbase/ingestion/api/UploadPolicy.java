package com.semanticbase.ingestion.api;

import com.semanticbase.config.ProtectionProperties;
import com.semanticbase.ingestion.extract.TikaExtractor;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

@Component
public class UploadPolicy {
    private static final Set<String> OFFICE = Set.of(
            "application/pdf",
            "application/msword",
            "application/vnd.ms-excel",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.oasis.opendocument.text",
            "application/vnd.oasis.opendocument.spreadsheet",
            "application/vnd.oasis.opendocument.presentation");
    private static final Map<String, String> CATEGORY_BY_EXTENSION = Map.ofEntries(
            Map.entry("pdf", "pdf"),
            Map.entry("doc", "word"), Map.entry("docx", "word"), Map.entry("odt", "word"),
            Map.entry("xls", "spreadsheet"), Map.entry("xlsx", "spreadsheet"), Map.entry("ods", "spreadsheet"),
            Map.entry("ppt", "presentation"), Map.entry("pptx", "presentation"), Map.entry("odp", "presentation"),
            Map.entry("csv", "text"), Map.entry("txt", "text"), Map.entry("md", "text"),
            Map.entry("rst", "text"), Map.entry("properties", "text"), Map.entry("sql", "text"),
            Map.entry("java", "text"), Map.entry("js", "text"), Map.entry("ts", "text"),
            Map.entry("py", "text"), Map.entry("go", "text"), Map.entry("rs", "text"),
            Map.entry("c", "text"), Map.entry("cpp", "text"), Map.entry("h", "text"),
            Map.entry("cs", "text"), Map.entry("yaml", "text"), Map.entry("yml", "text"),
            Map.entry("html", "markup"), Map.entry("htm", "markup"), Map.entry("xml", "markup"),
            Map.entry("json", "markup"));

    private final ProtectionProperties properties;
    private final TikaExtractor tika;
    private final MeterRegistry metrics;

    public UploadPolicy(ProtectionProperties properties, TikaExtractor tika) {
        this(properties, tika, new SimpleMeterRegistry());
    }

    @Autowired
    public UploadPolicy(ProtectionProperties properties, TikaExtractor tika, MeterRegistry metrics) {
        this.properties = properties;
        this.tika = tika;
        this.metrics = metrics;
    }

    public String validate(MultipartFile file, Path staged) throws IOException {
        if (file == null || file.isEmpty()) {
            throw reject(HttpStatus.BAD_REQUEST, "empty", "file is empty");
        }
        if (file.getSize() > properties.getUpload().getMaxBytes()) {
            throw reject(HttpStatus.PAYLOAD_TOO_LARGE, "size",
                    "file exceeds the " + properties.getUpload().getMaxBytes() + " byte limit");
        }
        String original = file.getOriginalFilename();
        if (original == null || original.isBlank() || original.length() > 255
                || original.chars().anyMatch(Character::isISOControl)) {
            throw reject(HttpStatus.BAD_REQUEST, "name", "file name is invalid");
        }
        String extension = extension(original);
        if (!properties.getUpload().getAllowedExtensions().contains(extension)) {
            throw reject(HttpStatus.BAD_REQUEST, "extension",
                    "file extension is not permitted: ." + extension);
        }
        String declared = normalize(file.getContentType());
        if (declared.isEmpty() || !allowedMime(declared)) {
            throw reject(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "declared_type",
                    "declared content type is not permitted: " + declared);
        }
        if (isZipPackage(extension)) validateArchive(staged);

        String detected;
        try {
            detected = normalize(tika.detect(staged));
        } catch (IOException e) {
            throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "detection",
                    "uploaded content could not be safely identified");
        }
        if (!allowedMime(detected)) {
            throw reject(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "detected_type",
                    "detected content type is not permitted: " + detected);
        }
        String expectedCategory = CATEGORY_BY_EXTENSION.get(extension);
        if (expectedCategory == null || !expectedCategory.equals(category(detected, extension))) {
            throw reject(HttpStatus.BAD_REQUEST, "mismatch",
                    "file extension, declared type, and detected content do not match");
        }
        if (!category(declared, extension).equals(expectedCategory)) {
            throw reject(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "declared_mismatch",
                    "declared content type does not match the file extension");
        }
        metrics.counter("semanticbase.uploads", "outcome", "accepted").increment();
        return detected;
    }

    private static String extension(String name) {
        int separator = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = name.substring(separator + 1);
        int dot = base.lastIndexOf('.');
        return dot <= 0 || dot == base.length() - 1
                ? "" : base.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean allowedMime(String mime) {
        return OFFICE.contains(mime)
                || mime.startsWith("text/")
                || mime.equals("application/json")
                || mime.equals("application/xml")
                || mime.equals("application/xhtml+xml")
                || mime.equals("application/x-yaml");
    }

    private static String category(String mime, String extension) {
        if (mime.equals("application/pdf")) return "pdf";
        if (mime.contains("word") || mime.equals("application/msword")) return "word";
        if (mime.equals("application/vnd.oasis.opendocument.text")) return "word";
        if (mime.contains("spreadsheet") || mime.contains("excel")) return "spreadsheet";
        if (mime.equals("application/vnd.oasis.opendocument.spreadsheet")) return "spreadsheet";
        if (mime.contains("presentation") || mime.contains("powerpoint")) return "presentation";
        if (mime.equals("application/vnd.oasis.opendocument.presentation")) return "presentation";
        if (mime.startsWith("text/")
                && (extension.equals("html") || extension.equals("htm")
                || extension.equals("xml") || extension.equals("json"))) {
            return "markup";
        }
        if (mime.startsWith("text/")) return "text";
        if (mime.contains("xml") || mime.contains("json") || mime.contains("yaml")) return "markup";
        return mime;
    }

    private static String normalize(String mime) {
        if (mime == null) return "";
        int separator = mime.indexOf(';');
        return (separator < 0 ? mime : mime.substring(0, separator)).trim().toLowerCase(Locale.ROOT);
    }

    private ResponseStatusException reject(HttpStatus status, String reason, String message) {
        rejected(reason);
        return new ResponseStatusException(status, message);
    }

    private void rejected(String reason) {
        metrics.counter("semanticbase.uploads", "outcome", "rejected", "reason", reason).increment();
    }

    private static boolean isZipPackage(String extension) {
        return Set.of("docx", "xlsx", "pptx", "odt", "ods", "odp").contains(extension);
    }

    void validateArchive(Path staged) {
        ProtectionProperties.Upload limits = properties.getUpload();
        try (ZipFile archive = new ZipFile(staged.toFile())) {
            var entries = archive.entries();
            int count = 0;
            long declaredExpanded = 0;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++count > limits.getMaxArchiveEntries()) {
                    throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_entries",
                            "archive contains too many entries");
                }
                long compressed = entry.getCompressedSize();
                long size = entry.getSize();
                if (size > 0 && size > limits.getMaxArchiveExpandedBytes() - declaredExpanded) {
                    throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_expansion",
                            "archive expansion exceeds configured safety limits");
                }
                declaredExpanded += Math.max(0, size);
                if (compressed > 0 && size > 0
                        && size / Math.max(1, compressed) > limits.getMaxArchiveEntryRatio()) {
                    throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_expansion",
                            "archive expansion exceeds configured safety limits");
                }
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_parse",
                    "archive could not be safely read");
        }

        long expanded = 0;
        int entries = 0;
        byte[] buffer = new byte[16 * 1024];
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(staged))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > limits.getMaxArchiveEntries()) {
                    throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_entries",
                            "archive contains too many entries");
                }
                long compressed = entry.getCompressedSize();
                long entrySize = entry.getSize();
                if (entrySize > limits.getMaxArchiveExpandedBytes()
                        || compressed >= 0 && entrySize >= 0
                        && entrySize > Math.max(1, compressed) * limits.getMaxArchiveEntryRatio()) {
                    throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_expansion",
                            "archive expansion exceeds configured safety limits");
                }
                int read;
                long currentExpanded = 0;
                while ((read = zip.read(buffer)) != -1) {
                    expanded += read;
                    currentExpanded += read;
                    if (expanded > limits.getMaxArchiveExpandedBytes()) {
                        throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_expansion",
                                "archive expansion exceeds configured safety limits");
                    }
                    if (compressed > 0
                            && currentExpanded > compressed * limits.getMaxArchiveEntryRatio()) {
                        throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_expansion",
                                "archive expansion exceeds configured safety limits");
                    }
                }
                zip.closeEntry();
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw reject(HttpStatus.UNPROCESSABLE_ENTITY, "archive_parse",
                    "archive could not be safely read");
        }
    }
}
