package com.semanticbase.ingestion.api;

import com.semanticbase.ingestion.api.dto.DocumentStatusResponse;
import com.semanticbase.ingestion.api.dto.IngestResponse;
import com.semanticbase.ingestion.pipeline.DocumentRepository;
import com.semanticbase.ingestion.pipeline.IngestionService;
import com.semanticbase.ingestion.pipeline.IngestionService.IngestResult;
import com.semanticbase.protection.InputValidator;
import com.semanticbase.protection.RateLimiter;
import com.semanticbase.security.TenantResolver;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class IngestController {

    private final IngestionService ingestion;
    private final DocumentRepository documents;
    private final TenantResolver tenants;
    private final UploadPolicy uploadPolicy;
    private final RateLimiter rateLimiter;
    private final InputValidator inputValidator;

    public IngestController(IngestionService ingestion,
                            DocumentRepository documents,
                            TenantResolver tenants,
                            UploadPolicy uploadPolicy,
                            RateLimiter rateLimiter,
                            InputValidator inputValidator) {
        this.ingestion = ingestion;
        this.documents = documents;
        this.tenants = tenants;
        this.uploadPolicy = uploadPolicy;
        this.rateLimiter = rateLimiter;
        this.inputValidator = inputValidator;
    }

    @PostMapping(value = "/ingest", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<IngestResponse> ingest(@RequestParam("file") MultipartFile file)
            throws IOException {
        String tenant = tenants.currentTenant();
        String user = inputValidator.user(tenants.currentUser());
        rateLimiter.checkIngest(tenant, user);

        Path stagedUpload = Files.createTempFile("semanticbase-ingest-", ".upload");
        try {
            file.transferTo(stagedUpload);
            String contentType = uploadPolicy.validate(file, stagedUpload);
            String sourceName = file.getOriginalFilename();
            IngestResult result = ingestion.submit(stagedUpload, contentType, sourceName, tenant);
            HttpStatus status = result.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED;
            return ResponseEntity.status(status)
                    .body(new IngestResponse(result.documentId(), result.status(), result.duplicate()));
        } finally {
            Files.deleteIfExists(stagedUpload);
        }
    }

    @GetMapping("/documents/{id}")
    public DocumentStatusResponse getDocument(@PathVariable UUID id) {
        return documents.findByTenantAndId(tenants.currentTenant(), id)
                .map(DocumentStatusResponse::from)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "document not found"));
    }

    @GetMapping("/documents")
    public List<DocumentStatusResponse> listDocuments(
            @RequestParam(defaultValue = "50") int limit) {
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        return documents.findRecent(tenants.currentTenant(), safeLimit).stream()
                .map(DocumentStatusResponse::from)
                .toList();
    }
}
