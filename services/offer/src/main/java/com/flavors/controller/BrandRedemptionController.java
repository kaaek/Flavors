package com.flavors.controller;

import com.flavors.dto.RedemptionScanRequest;
import com.flavors.platform.security.CurrentUser;
import com.flavors.service.impl.RedemptionService;
import com.flavors.service.impl.RedemptionService.Confirmation;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/brand/redemptions")
public class BrandRedemptionController {
    private final RedemptionService redemptions;

    public BrandRedemptionController(RedemptionService redemptions) {
        this.redemptions = redemptions;
    }

    @PostMapping("/scan")
    @ResponseStatus(HttpStatus.CREATED)
    Confirmation scan(@AuthenticationPrincipal CurrentUser user, @RequestBody(required = false)
                      RedemptionScanRequest request) {
        if (request == null) {
            return redemptions.scan(user.getId(), null, null, null);
        }
        var token = request.qrToken();
        return redemptions.scan(user.getId(), integer(request.branchId()), tokenText(token),
                integer(request.billCents()));
    }

    @PostMapping("/scan/check")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void checkCode(@AuthenticationPrincipal CurrentUser user, @RequestBody RedemptionScanRequest request) {
        redemptions.checkCode(user.getId(), integer(request.branchId()), tokenText(request.qrToken()));
    }

    private static String tokenText(JsonNode token) {
        return token != null && token.isString() ? token.asText() : null;
    }

    // Inspect the JSON type before conversion so decimals and strings cannot be coerced to cents.
    private static Long integer(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToLong() ? value.asLong() : null;
    }
}
