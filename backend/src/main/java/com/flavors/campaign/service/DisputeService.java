package com.flavors.campaign.service;

import com.flavors.campaign.dto.AdminDisputeDetailResponse;
import com.flavors.campaign.dto.AdminDisputeSummaryResponse;
import com.flavors.campaign.dto.DisputeEvidenceRequest;
import com.flavors.campaign.dto.DisputeResponse;
import java.util.List;

/**
 * UC-F8.1, EEC-54: the dispute over a campaign's payment. Opening one is {@code DisputeOpener}'s (both triggers); this
 * is what happens next: the two sides add evidence for three days (FR-F8.3), the admin reviews it (FR-F8.4) and decides
 * the creator's share once (FR-F8.5, FR-F8.6). Money is never touched here: the decision becomes a {@code SettleDispute}
 * command in the outbox, in the same transaction, and payment executes it (campaign decides, payment executes).
 */
public interface DisputeService {

    enum Side { BRAND, CREATOR }

    /** The dispute of a campaign the caller is a party to; another party's campaign (or none) is a 404. */
    DisputeResponse view(Side side, long userId, long campaignId);

    /** Adds one piece of evidence for the caller's side while the evidence window is open (FR-F8.3). */
    DisputeResponse addEvidence(Side side, long userId, long campaignId, DisputeEvidenceRequest request);

    /** FR-F8.4: open disputes, the oldest first. */
    List<AdminDisputeSummaryResponse> listOpen();

    /** FR-F8.4: one dispute with both sides' evidence; open or decided. */
    AdminDisputeDetailResponse detail(long disputeId);

    /**
     * FR-F8.5, FR-F8.6: decides the creator's share, 0 to 100, once. The same decision again returns it (a retried
     * request); a different one is refused with a 409 (TC-F8.1.4). No deadline stops the admin: the seven days are a
     * target the list shows, not a timer.
     */
    DisputeResponse decide(long adminId, long disputeId, int creatorSharePercent);
}
