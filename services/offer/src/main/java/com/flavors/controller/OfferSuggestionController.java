package com.flavors.controller;

import com.flavors.dto.OfferSuggestionResponse;
import com.flavors.platform.security.CurrentUser;
import com.flavors.service.impl.OfferSuggestionService;
import java.util.Optional;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
public class OfferSuggestionController {

    private static final String CREATOR_PATH = "/api/creator/campaigns/{campaignId}/offer/suggestion";
    private static final String BRAND_PATH = "/api/brand/campaigns/{campaignId}/offer/suggestion";

    private final OfferSuggestionService suggestions;

    public OfferSuggestionController(OfferSuggestionService suggestions) {
        this.suggestions = suggestions;
    }

    @GetMapping(CREATOR_PATH)
    ResponseEntity<OfferSuggestionResponse> getForCreator(@AuthenticationPrincipal CurrentUser user,
                                                          @PathVariable long campaignId) {
        return response(suggestions.getForCreator(user.getId(), campaignId));
    }

    @GetMapping(BRAND_PATH)
    ResponseEntity<OfferSuggestionResponse> getForBrand(@AuthenticationPrincipal CurrentUser user,
                                                        @PathVariable long campaignId) {
        return response(suggestions.getForBrand(user.getId(), campaignId));
    }

    @PutMapping(CREATOR_PATH)
    OfferSuggestionResponse save(@AuthenticationPrincipal CurrentUser user, @PathVariable long campaignId,
                                 @RequestBody SuggestionRequest request) {
        JsonNode text = request.text();
        return suggestions.save(user.getId(), campaignId, text != null && text.isString() ? text.asText() : null);
    }

    private static ResponseEntity<OfferSuggestionResponse> response(Optional<OfferSuggestionResponse> suggestion) {
        return suggestion.map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    record SuggestionRequest(JsonNode text) {
    }
}
