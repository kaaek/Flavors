import { apiFetch } from './client'
import type { StorefrontOffer } from './storefront'

export interface OfferClaim {
  qrToken: string | null
  status: 'UNUSED' | 'REDEEMED' | 'UNAVAILABLE'
  offer: StorefrontOffer
}

export const isClaimToken = (value: string) =>
  value.length === 43 && /^[A-Za-z0-9_-]{43}$/.test(value)

export const claimOffer = (offerId: number, phone: string, consentAccepted: boolean) =>
  apiFetch<OfferClaim>(`/api/public/offers/${offerId}/claims`, {
    method: 'POST',
    body: { phone, consentAccepted },
  })

export const getClaim = (token: string) =>
  apiFetch<OfferClaim>('/api/public/claims', { headers: { 'X-Claim-Token': token } })
