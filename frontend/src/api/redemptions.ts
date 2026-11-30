import { apiFetch } from './client'

export interface RedemptionConfirmation {
  redemptionId: number
  billCents: number
  discountPercent: number
  discountCents: number
  finalCents: number
  redeemedAt: string
}

export function scanRedemption(branchId: number, qrToken: string, billCents: number) {
  return apiFetch<RedemptionConfirmation>('/api/brand/redemptions/scan', {
    method: 'POST',
    body: { branchId, qrToken, billCents },
  })
}

export function checkScanCode(branchId: number, qrToken: string | null) {
  return apiFetch<void>('/api/brand/redemptions/scan/check', {
    method: 'POST',
    body: { branchId, qrToken },
  })
}
