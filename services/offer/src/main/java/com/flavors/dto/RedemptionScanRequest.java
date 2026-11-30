package com.flavors.dto;

import tools.jackson.databind.JsonNode;

public record RedemptionScanRequest(JsonNode qrToken, JsonNode branchId, JsonNode billCents) {

    @Override
    public String toString() {
        return "RedemptionScanRequest";
    }
}
