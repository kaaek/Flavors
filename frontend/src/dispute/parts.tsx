import type { Dispute, DisputeViewer } from '../api/disputes'
import { formatWhen } from '../proof/dates'

/** Only web links become clickable. The server already refuses anything else; this is a backstop. */
const isWebLink = (value: string) => /^https?:\/\//i.test(value)

/** Both sides' evidence, each item labelled with who added it (FR-F8.3, FR-F8.4). */
export function DisputeEvidenceList({
  evidence,
  viewer,
}: {
  evidence: Dispute['evidence']
  viewer: DisputeViewer | 'admin'
}) {
  if (evidence.length === 0) {
    return <p className="fl-hint">No evidence was added yet.</p>
  }
  const sideLabel = (side: 'BRAND' | 'CREATOR') =>
    (viewer === 'brand' && side === 'BRAND') || (viewer === 'creator' && side === 'CREATOR')
      ? 'You'
      : side === 'BRAND'
        ? 'The brand'
        : 'The creator'
  return (
    <ul className="fl-stack" aria-label="Evidence">
      {evidence.map((item) => (
        <li key={item.id}>
          <strong>{sideLabel(item.side)}</strong>{' '}
          <span className="fl-hint">{formatWhen(item.createdAt)}</span>
          {item.text && <p>{item.text}</p>}
          {item.link &&
            (isWebLink(item.link) ? (
              <a className="fl-link" href={item.link} target="_blank" rel="noopener noreferrer">
                {item.link}
              </a>
            ) : (
              <span>{item.link}</span>
            ))}
        </li>
      ))}
    </ul>
  )
}
