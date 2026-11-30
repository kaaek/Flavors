import type { CampaignStatus } from './campaigns'
import { apiFetch } from './client'

/** One campaign in the brand's performance list (UC-F13.1). Drafts are never listed. */
export interface BrandCampaignListItem {
  id: number
  name: string
  status: CampaignStatus
  creatorName: string | null
  /**
   * Over for good: payment released or refunded, dispute closed, cancelled or expired. The server decides it, so a
   * campaign in dispute is never past.
   */
  past: boolean
  updatedAt: string
}

/** Money figures of a campaign or of one branch. All amounts are integer cents. */
export interface Results {
  redemptions: number
  /** The bills before discount. */
  revenueCents: number
  discountCents: number
  /** What was paid for the creator (agreed price minus any refund) plus the discounts given. */
  costCents: number
  /** Null when there is no redemption yet. */
  costPerRedemptionCents: number | null
  /** (revenue - cost) / cost as a percentage: 66.7 means 66.7%. Null when there is no redemption yet. */
  roiPercent: number | null
}

export interface BranchResults extends Results {
  branchId: number
  name: string | null
}

export interface Engagement {
  views: number
  likes: number
  comments: number
  shares: number
  /** When the figures were last read from the creator's account. */
  lastUpdatedAt: string | null
  /** False when the creator disconnected the account: the figures are the last ones read. */
  accountConnected: boolean
}

export interface Redemption {
  redeemedAt: string
  branchName: string | null
  billCents: number
  discountCents: number
  /** Already masked by the server (NF-14); shown as it is. */
  phone: string
}

export interface BrandCampaignAnalytics {
  campaignId: number
  name: string
  status: CampaignStatus
  creator: { id: number; displayName: string } | null
  agreedPriceCents: number | null
  engagement: Engagement
  /** `refunded`: the whole creator price went back to the brand, so there is no ROI (as on the creator's page). */
  results: Results & { qrCodesIssued: number; refunded: boolean }
  branches: BranchResults[]
  recentRedemptions: Redemption[]
}

const base = '/api/brand/campaigns'

/** All the brand's campaigns except drafts, the most recently changed first. */
export const listBrandCampaignAnalytics = () =>
  apiFetch<BrandCampaignListItem[]>(`${base}/analytics`)

/** The figures of one campaign. 404 when it is not this brand's campaign. */
export const getBrandCampaignAnalytics = (campaignId: number) =>
  apiFetch<BrandCampaignAnalytics>(`${base}/${campaignId}/analytics`)
