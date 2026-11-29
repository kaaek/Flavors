package com.flavors.controller;

import com.flavors.dto.ClaimRequest;
import com.flavors.dto.ClaimResponse;
import com.flavors.service.impl.OfferClaimService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OfferClaimController {
    private final OfferClaimService claims;

    public OfferClaimController(OfferClaimService claims) {
        this.claims = claims;
    }

    @PostMapping("/api/public/offers/{offerId}/claims")
    ResponseEntity<ClaimResponse> claim(@PathVariable long offerId, @RequestBody ClaimRequest request) {
        return privateResponse(claims.claim(offerId, request));
    }

    @GetMapping("/api/public/claims")
    ResponseEntity<ClaimResponse> get(@RequestHeader(value = "X-Claim-Token", required = false) String token) {
        return privateResponse(claims.get(token));
    }

    private static ResponseEntity<ClaimResponse> privateResponse(ClaimResponse body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
