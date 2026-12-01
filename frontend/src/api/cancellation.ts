import { apiFetch } from './client'
import type { CampaignStatus } from './campaigns'

export type Viewer = 'brand' | 'creator'

export type CancellationStage =
  'BEFORE_ACCEPTANCE' | 'BEFORE_WORK' | 'WORK_STARTED' | 'NO_PROOF_BY_DEADLINE'

/** What cancelling would do with the money; DISPUTE_OPENED = work started, so it opens a dispute instead (EEC-54). */
export type CancellationOutcomePreview = 'NO_CHARGE' | 'FULL_REFUND' | 'DISPUTE_OPENED'

/** How a cancelled campaign ended (FR-F9.5). */
export interface CancelledInfo {
  cancelledBy: 'BRAND' | 'CREATOR'
  stage: CancellationStage
  outcome: 'NO_CHARGE' | 'FULL_REFUND' | 'DISPUTE_OPENED'
  cancelledAt: string
  /** The money is back with the brand (only meaningful for FULL_REFUND). */
  refunded: boolean
}

/** What a cancel would do right now (GET .../cancellation). The cancel request decides again on the server. */
export interface CancellationOptions {
  canCancel: boolean
  stage: CancellationStage | null
  outcome: CancellationOutcomePreview | null
  /** The one who cancels gets a warning on their profile (FR-F9.2). */
  warnsCanceller: boolean
  blockedReason: string | null
  /** The brand may move the last posting date, once (FR-F9.4). */
  canExtendPosting: boolean
  postingExtensionUsed: boolean
  lastPostingDate: string | null
  cancellation: CancelledInfo | null
}

export interface CancelResult {
  campaignId: number
  status: CampaignStatus
  stage: CancellationStage
  outcome: string
  warningIssued: boolean
  refundPending: boolean
  cancellationId: number | null
}

/** Statuses where the panel says something: what a cancel would do, or how it was cancelled. */
const PANEL_STATUSES: Record<Viewer, ReadonlySet<CampaignStatus>> = {
  brand: new Set([
    'AWAITING_CREATOR_RESPONSE',
    'COUNTERED',
    'AWAITING_CREATOR_RECONFIRMATION',
    'AWAITING_PAYMENT',
    'ACTIVE',
    'CORRECTIONS_REQUESTED',
    'PROOF_SUBMITTED',
    'CANCELLED',
  ]),
  creator: new Set([
    'AWAITING_PAYMENT',
    'ACTIVE',
    'CORRECTIONS_REQUESTED',
    'PROOF_SUBMITTED',
    'CANCELLED',
  ]),
}

export const showsCancellation = (viewer: Viewer, status: CampaignStatus) =>
  PANEL_STATUSES[viewer].has(status)

export const getCancellation = (viewer: Viewer, campaignId: number) =>
  apiFetch<CancellationOptions>(`/api/${viewer}/campaigns/${campaignId}/cancellation`)

/** Send a new key per click: a retry of the same click reuses it and gets the same answer (NF-6). */
export const cancelCampaign = (viewer: Viewer, campaignId: number, idempotencyKey: string) =>
  apiFetch<CancelResult>(`/api/${viewer}/campaigns/${campaignId}/cancel`, {
    method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey },
  })

/** FR-F9.4: no proof by the last posting date, so the brand moves the date, once. */
export const extendPostingDate = (campaignId: number, lastPostingDate: string) =>
  apiFetch<{ campaignId: number; lastPostingDate: string; postingExtensionUsed: boolean }>(
    `/api/brand/campaigns/${campaignId}/posting-extension`,
    { method: 'POST', body: { lastPostingDate } },
  )
