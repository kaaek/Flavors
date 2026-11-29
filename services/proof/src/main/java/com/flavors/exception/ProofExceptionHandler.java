package com.flavors.exception;

import com.flavors.campaign.api.CampaignUnavailableException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

/**
 * The delivery-proof handlers of the monolith's {@code GlobalExceptionHandler}, unchanged, plus the one new answer of
 * the split: campaign did not respond (503). Validation errors (400) come from the platform's
 * {@code PlatformExceptionHandler}.
 */
@RestControllerAdvice
public class ProofExceptionHandler {

    @ExceptionHandler(DeliveryProofNotFoundException.class)
    ResponseEntity<ProblemDetail> deliveryProofNotFound(DeliveryProofNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "Delivery proof not found", e.getMessage());
    }

    @ExceptionHandler(InvalidDeliveryProofException.class)
    ResponseEntity<ProblemDetail> invalidDeliveryProof(InvalidDeliveryProofException e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid delivery proof", e.getMessage());
    }

    @ExceptionHandler(DeliveryProofConflictException.class)
    ResponseEntity<ProblemDetail> deliveryProofConflict(DeliveryProofConflictException e) {
        return problem(HttpStatus.CONFLICT, "Delivery proof cannot be changed", e.getMessage());
    }

    @ExceptionHandler(ProofStorageException.class)
    ResponseEntity<ProblemDetail> proofStorage(ProofStorageException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Proof storage unavailable",
                "The screenshot service is temporarily unavailable. Please try again.");
    }

    /** Campaign did not answer: for a final submission the proof is stored, and sending it again completes it. */
    @ExceptionHandler(CampaignUnavailableException.class)
    ResponseEntity<ProblemDetail> campaignUnavailable(CampaignUnavailableException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Campaign unavailable",
                "The campaign service is temporarily unavailable. Your proof is saved; please send it again in a moment.");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ProblemDetail> uploadTooLarge(MaxUploadSizeExceededException e) {
        return problem(HttpStatus.CONTENT_TOO_LARGE, "Screenshot too large",
                "Each screenshot must be no larger than 5 MB, with at most 5 screenshots per proof.");
    }

    /**
     * A database constraint refused the change, for example two requests inserting the same row at the
     * same moment. The database message is not sent, because it names tables and columns.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> dataIntegrityViolation(DataIntegrityViolationException e) {
        return problem(HttpStatus.CONFLICT, "Conflict", "Someone changed this at the same time. Please try again.");
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        return ResponseEntity.status(status).body(problem);
    }
}
