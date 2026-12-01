package com.flavors.payment.dto;

import java.util.List;

public record CreatorPaymentsPage(List<CreatorPaymentResponse> content, int page, int size,
                                  long totalElements, int totalPages) {}
