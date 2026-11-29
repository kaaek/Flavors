import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { ApiError } from '../api/client'
import { addEvidence, getDispute, type Dispute, type DisputeViewer } from '../api/disputes'
import { Icon } from '../layout/Icon'
import { formatUSD } from '../lib/money'
import { formatWhen } from '../proof/dates'
import { DisputeEvidenceList } from './parts'
import { disputeSentence } from './text'

interface Props {
  campaignId: number
  viewer: DisputeViewer
  /** Changes whenever the campaign changes, so the panel asks the server again. */
  refreshKey: string
}

/** Mounted per campaign and role: a late answer belongs only to its own instance. */
export function DisputePanel(props: Props) {
  return <Panel key={`${props.viewer}:${props.campaignId}`} {...props} />
}

const isDispute = (value: unknown): value is Dispute =>
  typeof value === 'object' && value !== null && typeof (value as Dispute).disputeId === 'number'

/**
 * UC-F8.1, FR-F8.2 and FR-F8.3: the dispute on a campaign, from one side. It says why the payment is frozen, lets this
 * side add evidence for three days, and shows what the admin decided. A campaign with no dispute shows nothing.
 */
function Panel({ campaignId, viewer, refreshKey }: Props) {
  const [dispute, setDispute] = useState<Dispute | null>(null)
  const [text, setText] = useState('')
  const [link, setLink] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const load = useCallback(() => {
    let cancelled = false
    getDispute(viewer, campaignId)
      .then((fresh) => {
        if (!cancelled && isDispute(fresh)) setDispute(fresh)
      })
      .catch(() => undefined)
    return () => {
      cancelled = true
    }
  }, [viewer, campaignId])

  // eslint-disable-next-line react-hooks/exhaustive-deps -- refreshKey is the signal to ask again
  useEffect(load, [load, refreshKey])

  if (dispute === null) return null

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const updated = await addEvidence(viewer, campaignId, {
        text: text.trim() === '' ? null : text.trim(),
        link: link.trim() === '' ? null : link.trim(),
      })
      if (isDispute(updated)) setDispute(updated)
      setText('')
      setLink('')
    } catch (e) {
      setError(
        e instanceof ApiError
          ? (e.problem.errors?.link ?? e.problem.errors?.text ?? e.message)
          : 'Could not add the evidence. Please try again.',
      )
      load()
    } finally {
      setBusy(false)
    }
  }

  const decided = dispute.status === 'DECIDED'

  return (
    <section className="fl-card fl-section fl-stack" aria-label="Dispute">
      <h2 className="fl-card__title">Dispute</h2>
      <p>{disputeSentence(viewer, dispute)}</p>
      {dispute.reason && (
        <p>
          <strong>Why the brand rejected the work:</strong> {dispute.reason}
        </p>
      )}
      {!decided && (
        <p className="fl-hint">
          The payment of {formatUSD(dispute.agreedPriceCents)} stays frozen until an admin decides.
          Evidence can be added until {formatWhen(dispute.evidenceDeadline)}; the admin decides by{' '}
          {formatWhen(dispute.decisionDeadline)}.
        </p>
      )}
      {decided && dispute.settlement && (
        <div className="fl-stack">
          <p>
            <strong>Decision:</strong> the creator gets {dispute.creatorSharePercent}% of the
            payment. The decision is final.
          </p>
          <dl className="fl-kv">
            <dt>Creator&apos;s share</dt>
            <dd>{formatUSD(dispute.settlement.shareCents)}</dd>
            <dt>Platform fee (15% of the share)</dt>
            <dd>{formatUSD(dispute.settlement.feeCents)}</dd>
            <dt>Paid to the creator</dt>
            <dd>{formatUSD(dispute.settlement.creatorNetCents)}</dd>
            <dt>Refunded to the brand</dt>
            <dd>{formatUSD(dispute.settlement.refundedCents)}</dd>
          </dl>
          <p className="fl-hint">
            {dispute.settledAt
              ? `The money moved on ${formatWhen(dispute.settledAt)}.`
              : 'The money is being moved.'}
          </p>
        </div>
      )}

      <DisputeEvidenceList evidence={dispute.evidence} viewer={viewer} />

      {error && (
        <div className="fl-alert fl-alert--danger" role="alert">
          <Icon name="alert" />
          <div>{error}</div>
        </div>
      )}
      {dispute.canAddEvidence ? (
        <form className="fl-stack" onSubmit={(event) => void submit(event)}>
          <div className="fl-field">
            <label className="fl-label" htmlFor="dispute-text">
              Your evidence <small>(what happened)</small>
            </label>
            <textarea
              id="dispute-text"
              className="fl-textarea"
              maxLength={2000}
              value={text}
              onChange={(event) => setText(event.target.value)}
            />
          </div>
          <div className="fl-field">
            <label className="fl-label" htmlFor="dispute-link">
              A link <small>(optional)</small>
            </label>
            <input
              id="dispute-link"
              className="fl-input"
              type="url"
              placeholder="https://"
              value={link}
              onChange={(event) => setLink(event.target.value)}
            />
          </div>
          <div className="fl-actions">
            <button
              className="fl-btn fl-btn--primary"
              type="submit"
              disabled={busy || (text.trim() === '' && link.trim() === '')}
            >
              {busy ? 'Adding...' : 'Add evidence'}
            </button>
          </div>
        </form>
      ) : (
        !decided && (
          <p className="fl-hint">
            The three days for evidence have passed. The admin decides with what was added.
          </p>
        )
      )}
    </section>
  )
}
