import type { Dispute, DisputeViewer } from '../api/disputes'

/** What opened the dispute, in the words of the person reading. */
export function disputeSentence(viewer: DisputeViewer | 'admin', dispute: Dispute): string {
  if (dispute.origin === 'REJECTION') {
    return viewer === 'brand'
      ? 'You rejected the delivered work, so a dispute was opened.'
      : viewer === 'creator'
        ? 'The brand rejected your delivered work, so a dispute was opened.'
        : 'The brand rejected the delivered work, so a dispute was opened.'
  }
  return 'The campaign was cancelled after work had started, so a dispute was opened.'
}
