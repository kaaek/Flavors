import type { CampaignStatus } from './campaigns'
import { apiFetch } from './client'

/** UC-F8.1. Money is in cents everywhere; lib/money turns it into dollars only for display. */
export type DisputeViewer = 'brand' | 'creator'

export type DisputeOrigin = 'REJECTION' | 'CANCELLATION'

export interface DisputeEvidence {
  id: number
  side: 'BRAND' | 'CREATOR'
  text: string | null
  link: string | null
  createdAt: string
}

/** What a decision moves: share = price x percent, fee = 15% of the share only, net = share - fee, refund = rest. */
export interface DisputeSettlement {
  shareCents: number
  feeCents: number
  creatorNetCents: number
  refundedCents: number
}

export interface Dispute {
  disputeId: number
  campaignId: number
  campaignName: string
  campaignStatus: CampaignStatus
  origin: DisputeOrigin
  status: 'OPEN' | 'DECIDED'
  openedAt: string
  /** Both sides may add evidence until this moment (three days after the dispute opened). */
  evidenceDeadline: string
  /** When the admin is expected to decide (seven days). Nothing happens automatically when it passes. */
  decisionDeadline: string
  canAddEvidence: boolean
  /** The brand's reason for rejecting the work; null when a cancellation opened the dispute. */
  reason: string | null
  agreedPriceCents: number
  creatorSharePercent: number | null
  decidedAt: string | null
  /** When the money of the decision was confirmed; null until then. */
  settledAt: string | null
  settlement: DisputeSettlement | null
  evidence: DisputeEvidence[]
}

export interface AdminDisputeSummary {
  disputeId: number
  campaignId: number
  campaignName: string
  brandName: string
  creatorName: string | null
  origin: DisputeOrigin
  openedAt: string
  evidenceDeadline: string
  decisionDeadline: string
  overdue: boolean
  evidenceCount: number
  agreedPriceCents: number
}

export interface AdminDisputeDetail {
  dispute: Dispute
  brandName: string
  creatorName: string | null
  escrowStatus: string | null
  latestSubmissionId: number | null
  overdue: boolean
  agreement: {
    startDate: string | null
    lastPostingDate: string | null
    contentRequirements: string | null
    screenshotsRequired: boolean
    deliverables: { platform: string; type: string; count: number }[]
  }
}

/** A disputed campaign shows the dispute; a completed one keeps showing how it ended (the read answers 404 if none). */
export const showsDispute = (status: CampaignStatus) =>
  status === 'DISPUTED' || status === 'COMPLETED'

export const getDispute = (viewer: DisputeViewer, campaignId: number) =>
  apiFetch<Dispute>(`/api/${viewer}/campaigns/${campaignId}/dispute`)

export const addEvidence = (
  viewer: DisputeViewer,
  campaignId: number,
  evidence: { text: string | null; link: string | null },
) =>
  apiFetch<Dispute>(`/api/${viewer}/campaigns/${campaignId}/dispute/evidence`, {
    method: 'POST',
    body: evidence,
  })

export const listOpenDisputes = () => apiFetch<AdminDisputeSummary[]>('/api/admin/disputes')

export const getAdminDispute = (disputeId: number) =>
  apiFetch<AdminDisputeDetail>(`/api/admin/disputes/${disputeId}`)

export const decideDispute = (disputeId: number, creatorSharePercent: number) =>
  apiFetch<Dispute>(`/api/admin/disputes/${disputeId}/decision`, {
    method: 'POST',
    body: { creatorSharePercent },
  })

/**
 * The same arithmetic the server does (HALF_UP on whole cents, the fee on the creator's share only), so the admin sees
 * what a choice moves before confirming. The server computes the real amounts; this is only a preview.
 */
export function previewSettlement(priceCents: number, percent: number): DisputeSettlement {
  const roundHalfUp = (cents: number, pct: number) => Math.floor((cents * pct * 2 + 100) / 200)
  const shareCents = roundHalfUp(priceCents, percent)
  const feeCents = roundHalfUp(shareCents, 15)
  return {
    shareCents,
    feeCents,
    creatorNetCents: shareCents - feeCents,
    refundedCents: priceCents - shareCents,
  }
}
