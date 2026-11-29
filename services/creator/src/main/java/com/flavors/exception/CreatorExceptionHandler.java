package com.flavors.exception;

import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class CreatorExceptionHandler {

    @ExceptionHandler(DuplicateEmailException.class)
    ProblemDetail duplicateEmail(DuplicateEmailException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
    }

    @ExceptionHandler(IdentityUnavailableException.class)
    ProblemDetail identityUnavailable(IdentityUnavailableException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, exception.getMessage());
    }

    @ExceptionHandler(ValidationFailedException.class)
    ProblemDetail validationFailed(ValidationFailedException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, exception.getMessage());
        problem.setProperty("errors", Map.of(exception.getField(), exception.getMessage()));
        return problem;
    }

    @ExceptionHandler(CreatorNotFoundException.class)
    ProblemDetail creatorNotFound(CreatorNotFoundException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
    }

    @ExceptionHandler(StorefrontNotFoundException.class)
    ProblemDetail storefrontNotFound(StorefrontNotFoundException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
    }

    /**
     * Without this, a {@code ResponseStatusException} (e.g. the 503 from the offer client) is forwarded to {@code /error},
     * which the security chain does not permit, so an anonymous caller of a public endpoint would see 401.
     */
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail responseStatus(ResponseStatusException exception) {
        return ProblemDetail.forStatusAndDetail(exception.getStatusCode(), exception.getReason());
    }

    @ExceptionHandler(ReviewNotAllowedException.class)
    ProblemDetail reviewNotAllowed(ReviewNotAllowedException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
    }

    @ExceptionHandler(InvalidPortfolioException.class)
    ResponseEntity<ProblemDetail> invalidPortfolio(InvalidPortfolioException e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid portfolio", e.getMessage());
    }

    @ExceptionHandler(PortfolioNotAvailableException.class)
    ResponseEntity<ProblemDetail> portfolioNotAvailable(PortfolioNotAvailableException e) {
        return problem(HttpStatus.CONFLICT, "Portfolio not available", e.getMessage());
    }

    @ExceptionHandler(AlreadyFeaturedException.class)
    ResponseEntity<ProblemDetail> alreadyFeatured(AlreadyFeaturedException e) {
        return problem(HttpStatus.CONFLICT, "Already featured", e.getMessage());
    }

    @ExceptionHandler(FeatureNotFoundException.class)
    ResponseEntity<ProblemDetail> featureNotFound(FeatureNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "Not featured", e.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail dataIntegrityViolation() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "Someone changed this at the same time. Please try again.");
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        return ResponseEntity.status(status).body(problem);
    }
}
