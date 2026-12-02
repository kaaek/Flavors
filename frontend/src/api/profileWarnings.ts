import { apiFetch } from './client'

/** FR-F9.2: a warning left on a profile when its owner cancelled an accepted campaign. */
export interface ProfileWarning {
  campaignId: number
  reason: string
  createdAt: string
}

/** What a brand sees on a creator's portfolio: only when, so another brand's campaign name never shows. */
export interface CreatorWarning {
  createdAt: string
}

export const getMyWarnings = () => apiFetch<ProfileWarning[]>('/api/creator/warnings')

export const getCreatorWarnings = (creatorId: number) =>
  apiFetch<CreatorWarning[]>(`/api/brand/creators/${creatorId}/warnings`)
