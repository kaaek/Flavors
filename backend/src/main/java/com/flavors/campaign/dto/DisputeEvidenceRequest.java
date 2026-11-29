package com.flavors.campaign.dto;

/** One piece of evidence (FR-F8.3): text, a link (http or https), or both. */
public record DisputeEvidenceRequest(String text, String link) {
}
