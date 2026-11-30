package com.flavors.controller;

import com.flavors.contracts.internal.v1.InternalCreatorsV1;
import com.flavors.enums.SocialAccountStatus;
import com.flavors.platform.web.ProblemException;
import com.flavors.repository.SocialAccountRepository;
import com.flavors.repository.SocialPostMetricRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InternalCreatorAnalyticsController {

    private final SocialPostMetricRepository metrics;
    private final SocialAccountRepository accounts;
    private final byte[] key;

    public InternalCreatorAnalyticsController(SocialPostMetricRepository metrics, SocialAccountRepository accounts,
                                              @Value("${flavors.internal.key:}") String key) {
        this.metrics = metrics;
        this.accounts = accounts;
        this.key = key.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping(InternalCreatorsV1.ENGAGEMENT_PATH)
    InternalCreatorsV1.Engagement engagement(@PathVariable long creatorId, @PathVariable long campaignId,
            @RequestHeader(value = InternalCreatorsV1.KEY_HEADER, required = false) String presented) {
        requireKey(presented);
        var engagement = metrics.engagement(creatorId, campaignId);
        return new InternalCreatorsV1.Engagement(engagement.getViews(), engagement.getLikes(),
                engagement.getComments(), engagement.getShares());
    }

    /**
     * EX-F13.1.3: when the creator disconnects, the brand still sees the last figures with their time. The figures are
     * "connected" when every account behind the campaign's posts still pulls; with no linked post yet, when the creator
     * has at least one connected account.
     */
    @GetMapping(InternalCreatorsV1.ENGAGEMENT_FRESHNESS_PATH)
    InternalCreatorsV1.EngagementFreshness engagementFreshness(@PathVariable long creatorId,
            @PathVariable long campaignId,
            @RequestHeader(value = InternalCreatorsV1.KEY_HEADER, required = false) String presented) {
        requireKey(presented);
        Instant lastPulledAt = metrics.lastPulledAt(creatorId, campaignId).orElse(null);
        boolean connected = lastPulledAt == null
                ? accounts.existsByCreatorIdAndStatus(creatorId, SocialAccountStatus.CONNECTED)
                : metrics.countDisconnectedAccounts(creatorId, campaignId) == 0;
        return new InternalCreatorsV1.EngagementFreshness(lastPulledAt, connected);
    }

    private void requireKey(String presented) {
        if (key.length == 0) {
            throw new ProblemException(HttpStatus.SERVICE_UNAVAILABLE, "The internal API is not configured.");
        }
        if (presented == null || !MessageDigest.isEqual(key, presented.getBytes(StandardCharsets.UTF_8))) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "Missing or wrong internal key.");
        }
    }
}
