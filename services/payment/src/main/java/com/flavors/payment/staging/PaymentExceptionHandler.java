package com.flavors.payment.staging;

import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.CampaignResponseStateException;
import com.flavors.exception.IdempotencyConflictException;
import com.flavors.exception.PaymentAlreadyPaidException;
import com.flavors.exception.PaymentNotFoundException;
import com.flavors.exception.PaymentProviderException;
import com.flavors.exception.ValidationFailedException;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The answers the monolith's {@code GlobalExceptionHandler} gave for payment's exceptions, with the same statuses,
 * titles and details, so the frontend sees no difference when the public payment URLs move to this service.
 */
@RestControllerAdvice(basePackages = "com.flavors.payment.controller")
public class PaymentExceptionHandler {

    @ExceptionHandler(CampaignNotFoundException.class)
    ProblemDetail campaignNotFound(CampaignNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Campaign not found", exception.getMessage());
    }

    @ExceptionHandler(PaymentNotFoundException.class)
    ProblemDetail paymentNotFound(PaymentNotFoundException exception) {
        return problem(HttpStatus.NOT_FOUND, "Payment not found", exception.getMessage());
    }

    @ExceptionHandler(CampaignUnavailableException.class)
    ProblemDetail campaignUnavailable() {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Campaign unavailable",
                "The campaign service is temporarily unavailable. Please try again.");
    }

    /** Pay on a campaign that can't be paid now (window closed, attempt ended, another payment running, other provider). */
    @ExceptionHandler(CampaignResponseStateException.class)
    ProblemDetail campaignResponseState(CampaignResponseStateException exception) {
        return problem(HttpStatus.CONFLICT, "Request can't be answered", exception.getMessage());
    }

    @ExceptionHandler(PaymentAlreadyPaidException.class)
    ProblemDetail paymentAlreadyPaid(PaymentAlreadyPaidException exception) {
        return problem(HttpStatus.CONFLICT, "Already paid", exception.getMessage());
    }

    /** Payments switched off answers 503; a provider that failed or is unreachable answers 502 and nothing changed. */
    @ExceptionHandler(PaymentProviderException.class)
    ProblemDetail paymentProvider(PaymentProviderException exception) {
        if (exception.isDisabled()) {
            return problem(HttpStatus.SERVICE_UNAVAILABLE, "Payments unavailable", exception.getMessage());
        }
        return problem(HttpStatus.BAD_GATEWAY, "Payment provider unavailable",
                "The payment provider did not answer, so no new payment was opened. Please try again in a moment.");
    }

    @ExceptionHandler(ValidationFailedException.class)
    ProblemDetail validationFailed(ValidationFailedException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, exception.getMessage());
        problem.setProperty("errors", Map.of(exception.getField(), exception.getMessage()));
        return problem;
    }

    /** The same Idempotency-Key was sent for a different request. */
    @ExceptionHandler(IdempotencyConflictException.class)
    ProblemDetail idempotencyConflict(IdempotencyConflictException exception) {
        return problem(HttpStatus.CONFLICT, "Idempotency key reused", exception.getMessage());
    }

    /** Two requests changed the same row at once. The database message names tables, so it is not sent. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail dataIntegrityViolation() {
        return problem(HttpStatus.CONFLICT, "Conflict", "Someone changed this at the same time. Please try again.");
    }

    private static ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        return problem;
    }
}
