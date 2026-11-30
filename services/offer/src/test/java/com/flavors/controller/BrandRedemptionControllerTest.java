package com.flavors.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.flavors.dto.RedemptionScanRequest;
import com.flavors.platform.security.CurrentUser;
import com.flavors.platform.security.Role;
import com.flavors.service.impl.RedemptionService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class BrandRedemptionControllerTest {
    private final RedemptionService redemptions = mock(RedemptionService.class);
    private final BrandRedemptionController controller = new BrandRedemptionController(redemptions);
    private final CurrentUser principal = new CurrentUser(7, "cashier@example.com", Role.BRAND, false);
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void passesExactCentsAndTheAuthenticatedBrandAndRedactsTheToken() {
        String token = "x".repeat(43);
        var request = json.readValue("""
                {"qrToken":"%s","branchId":12,"billCents":9223372036854775807}
                """.formatted(token), RedemptionScanRequest.class);

        assertThat(request.toString()).doesNotContain(token);
        controller.scan(principal, request);
        verify(redemptions).scan(7L, 12L, token, Long.MAX_VALUE);
    }

    @Test
    void treatsAnEmptyBodyAsAnIncompleteScan() {
        controller.scan(principal, null);
        verify(redemptions).scan(7L, null, null, null);
    }
}
