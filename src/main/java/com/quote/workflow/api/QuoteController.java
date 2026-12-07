package com.quote.workflow.api;

import com.quote.workflow.api.ApiDtos.DocumentUploadResponse;
import com.quote.workflow.api.ApiDtos.HealthResponse;
import com.quote.workflow.api.ApiDtos.JobDetailResponse;
import com.quote.workflow.api.ApiDtos.QuoteBatchResponse;
import com.quote.workflow.api.ApiDtos.ReviewRequest;
import com.quote.workflow.api.ApiDtos.ReviewResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class QuoteController {

    private final QuoteService quoteService;

    public QuoteController(QuoteService quoteService) {
        this.quoteService = quoteService;
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<DocumentUploadResponse> uploadDocument(
            @RequestParam(name = "supplier_id", required = false) String supplierId,
            @RequestParam(name = "file", required = false) MultipartFile file) {
        DocumentUploadResponse response = quoteService.uploadDocument(supplierId, file);
        HttpStatus status = response.deduplicated() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(response);
    }

    @GetMapping("/jobs/{job_id}")
    public ResponseEntity<JobDetailResponse> getJob(@PathVariable("job_id") String jobId) {
        return ResponseEntity.ok(quoteService.getJobDetail(jobId));
    }

    @PostMapping("/jobs/{job_id}/review")
    public ResponseEntity<ReviewResponse> submitReview(
            @PathVariable("job_id") String jobId,
            @RequestBody(required = false) ReviewRequest request) {
        return ResponseEntity.ok(quoteService.submitReview(jobId, request));
    }

    @GetMapping("/quotes/batches/{batch_id}")
    public ResponseEntity<QuoteBatchResponse> getQuoteBatch(@PathVariable("batch_id") String batchId) {
        return ResponseEntity.ok(quoteService.getQuoteBatch(batchId));
    }

    @GetMapping("/health")
    public ResponseEntity<HealthResponse> health() {
        return ResponseEntity.ok(new HealthResponse("UP"));
    }
}
