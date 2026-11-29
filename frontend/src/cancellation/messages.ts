import type { CancellationOptions, Viewer } from '../api/cancellation'

/** What the Cancel button would do, in the words of the person looking at it (UC-F9.1 stage rules). */
export function whatCancelDoes(viewer: Viewer, options: CancellationOptions): string {
  const you = viewer === 'brand' ? 'brand' : 'creator'
  const warning = options.warnsCanceller ? ` A warning is added to your ${you} profile.` : ''
  switch (options.stage) {
    case 'BEFORE_ACCEPTANCE':
      return 'The creator has not accepted yet, so you can cancel for free. Nothing is charged.'
    case 'BEFORE_WORK':
      if (options.outcome === 'NO_CHARGE') {
        return `The brand has not paid yet. If you cancel now, nothing is charged.${warning}`
      }
      return viewer === 'brand'
        ? `Work has not started. If you cancel, your payment is refunded in full.${warning}`
        : `Work has not started. If you cancel, the brand is refunded in full.${warning}`
    case 'NO_PROOF_BY_DEADLINE':
      return 'No proof arrived by the last posting date. You can cancel and get a full refund.'
    case 'WORK_STARTED':
      return options.canCancel
        ? 'Work has started, so cancelling does not cancel the campaign. It opens a dispute: the payment stays frozen, both sides can add evidence for three days, and an admin decides how the payment is shared.'
        : (options.blockedReason ?? 'This campaign cannot be cancelled.')
    default:
      return options.blockedReason ?? 'This campaign cannot be cancelled.'
  }
}

/** How a cancelled campaign ended, from the viewer's side (FR-F9.5). */
export function howItWasCancelled(viewer: Viewer, options: CancellationOptions): string | null {
  const c = options.cancellation
  if (c === null) return null
  const mine = (viewer === 'brand') === (c.cancelledBy === 'BRAND')
  const who = mine ? 'You' : c.cancelledBy === 'BRAND' ? 'The brand' : 'The creator'
  const money =
    c.outcome === 'NO_CHARGE'
      ? 'Nothing was charged.'
      : c.outcome === 'FULL_REFUND'
        ? c.refunded
          ? 'The payment was refunded to the brand in full.'
          : 'The payment is being refunded to the brand in full.'
        : 'It went to the dispute process.'
  const why =
    c.stage === 'NO_PROOF_BY_DEADLINE' ? ' because no proof arrived by the last posting date' : ''
  return `${who} cancelled this campaign${why}. ${money}`
}
