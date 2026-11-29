package com.flavors.payment.staging;

import com.flavors.campaign.api.CampaignUnavailableException;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.PaymentNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class PaymentExceptionHandler {

    @ExceptionHandler(CampaignNotFoundException.class)
    ProblemDetail campaignNotFound(CampaignNotFoundException exception) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setTitle("Campaign not found");
        return problem;
    }

    @ExceptionHandler(PaymentNotFoundException.class)
    ProblemDetail paymentNotFound(PaymentNotFoundException exception) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setTitle("Payment not found");
        return problem;
    }

    @ExceptionHandler(CampaignUnavailableException.class)
    ProblemDetail campaignUnavailable() {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The campaign service is temporarily unavailable. Please try again.");
        problem.setTitle("Campaign unavailable");
        return problem;
    }
}
