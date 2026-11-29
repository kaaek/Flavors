import { useCallback, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { ApiError, apiFetch } from '../api/client'
import { decideDispute, getAdminDispute, previewSettlement, type Dispute } from '../api/disputes'
import type { DeliveryProof } from '../api/proof'
import { DisputeEvidenceList } from '../dispute/parts'
import { disputeSentence } from '../dispute/text'
import { Icon } from '../layout/Icon'
import { useFetchWith } from '../layout/useFetch'
import { formatUSD } from '../lib/money'
import { ProofVersion } from '../proof/ProofRounds'
import { formatWhen } from '../proof/dates'

/**
 * FR-F8.4, FR-F8.5: the admin reviews one dispute (the campaign, the proof and both sides' evidence) and decides the
 * creator's share, 0 to 100, once. The decision is final, so the button asks twice.
 */
export function DisputeReviewPage() {
  const { id } = useParams()
  const disputeId = Number(id)
  const load = useCallback(() => getAdminDispute(disputeId), [disputeId])
  const detail = useFetchWith(load)

  const [percent, setPercent] = useState(50)
  const [confirming, setConfirming] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [decided, setDecided] = useState<Dispute | null>(null)

  if (detail.status === 'loading') return <p>Loading the dispute...</p>
  if (detail.status === 'error') {
    return (
      <div className="fl-alert fl-alert--danger" role="alert">
        <Icon name="alert" />
        <div>Could not load this dispute.</div>
      </div>
    )
  }

  const { dispute: loaded, brandName, creatorName, escrowStatus, overdue, agreement } = detail.data
  const dispute = decided ?? loaded
  const isOpen = dispute.status === 'OPEN'
  const preview = previewSettlement(dispute.agreedPriceCents, percent)

  async function decide() {
    setBusy(true)
    setError(null)
    try {
      setDecided(await decideDispute(disputeId, percent))
      setConfirming(false)
    } catch (e) {
      setError(
        e instanceof ApiError ? e.message : 'Could not record the decision. Please try again.',
      )
      setConfirming(false)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>Dispute: {dispute.campaignName}</h1>
          <p>
            {brandName} and {creatorName ?? '—'}. {disputeSentence('admin', dispute)}
          </p>
        </div>
        <Link className="fl-btn fl-btn--outline" to="/admin/disputes">
          Back to the list
        </Link>
      </header>

      <section className="fl-card fl-section fl-stack" aria-label="Campaign">
        <h2 className="fl-card__title">The campaign</h2>
        <dl className="fl-kv">
          <dt>Agreed price</dt>
          <dd>{formatUSD(dispute.agreedPriceCents)}</dd>
          <dt>Payment</dt>
          <dd>{escrowStatus ?? '—'}</dd>
          <dt>Dispute opened</dt>
          <dd>{formatWhen(dispute.openedAt)}</dd>
          <dt>Evidence until</dt>
          <dd>{formatWhen(dispute.evidenceDeadline)}</dd>
          <dt>Decide by</dt>
          <dd>
            {formatWhen(dispute.decisionDeadline)}
            {overdue && <span className="fl-chip fl-chip--danger"> Overdue</span>}
          </dd>
          {agreement.contentRequirements && (
            <>
              <dt>Agreed content</dt>
              <dd>{agreement.contentRequirements}</dd>
            </>
          )}
          <dt>Dates</dt>
          <dd>
            {agreement.startDate ?? '—'} to {agreement.lastPostingDate ?? '—'}
          </dd>
        </dl>
        {dispute.reason && (
          <p>
            <strong>The brand&apos;s reason for rejecting the work:</strong> {dispute.reason}
          </p>
        )}
      </section>

      <ProofSection campaignId={dispute.campaignId} />

      <section className="fl-card fl-section fl-stack" aria-label="Evidence">
        <h2 className="fl-card__title">Evidence from both sides</h2>
        <DisputeEvidenceList evidence={dispute.evidence} viewer="admin" />
      </section>

      <section className="fl-card fl-section fl-stack" aria-label="Decision">
        <h2 className="fl-card__title">Decision</h2>
        {error && (
          <div className="fl-alert fl-alert--danger" role="alert">
            <Icon name="alert" />
            <div>{error}</div>
          </div>
        )}
        {!isOpen && dispute.settlement && (
          <>
            <p>
              Decided: the creator gets {dispute.creatorSharePercent}%.{' '}
              {formatUSD(dispute.settlement.creatorNetCents)} goes to the creator after the platform
              fee of {formatUSD(dispute.settlement.feeCents)}, and{' '}
              {formatUSD(dispute.settlement.refundedCents)} is refunded to the brand. This decision
              is final.
            </p>
            <p className="fl-hint">
              {dispute.settledAt
                ? `The money moved on ${formatWhen(dispute.settledAt)}.`
                : 'The money is being moved.'}
            </p>
          </>
        )}
        {isOpen && (
          <>
            <div className="fl-field">
              <label className="fl-label" htmlFor="creator-share">
                The creator&apos;s share <small>(0% refunds the brand in full)</small>
              </label>
              <input
                id="creator-share"
                className="fl-input"
                type="number"
                min={0}
                max={100}
                step={1}
                value={percent}
                disabled={confirming}
                onChange={(event) =>
                  setPercent(
                    Math.min(100, Math.max(0, Math.round(Number(event.target.value) || 0))),
                  )
                }
              />
            </div>
            <dl className="fl-kv" aria-label="What this moves">
              <dt>The creator&apos;s share</dt>
              <dd>{formatUSD(preview.shareCents)}</dd>
              <dt>Platform fee (15% of the share)</dt>
              <dd>{formatUSD(preview.feeCents)}</dd>
              <dt>Paid to the creator</dt>
              <dd>{formatUSD(preview.creatorNetCents)}</dd>
              <dt>Refunded to the brand</dt>
              <dd>{formatUSD(preview.refundedCents)}</dd>
            </dl>
            {!confirming ? (
              <div className="fl-actions">
                <button
                  className="fl-btn fl-btn--primary"
                  type="button"
                  onClick={() => setConfirming(true)}
                >
                  Decide
                </button>
              </div>
            ) : (
              <div className="fl-stack">
                <p role="alert">
                  This is final. Nobody can change the decision afterwards. The creator gets{' '}
                  {percent}% and the brand is refunded the rest.
                </p>
                <div className="fl-actions">
                  <button
                    className="fl-btn fl-btn--danger"
                    type="button"
                    disabled={busy}
                    onClick={() => void decide()}
                  >
                    {busy ? 'Deciding...' : `Yes, give the creator ${percent}%`}
                  </button>
                  <button
                    className="fl-btn fl-btn--outline"
                    type="button"
                    disabled={busy}
                    onClick={() => setConfirming(false)}
                  >
                    Go back
                  </button>
                </div>
              </div>
            )}
          </>
        )}
      </section>
    </div>
  )
}

/** The newest proof version the creator sent, read from the proof service's own admin endpoint. */
function ProofSection({ campaignId }: { campaignId: number }) {
  const load = useCallback(
    () => apiFetch<DeliveryProof>(`/api/admin/campaigns/${campaignId}/proof`),
    [campaignId],
  )
  const proof = useFetchWith(load)
  const latest =
    proof.status === 'ready'
      ? proof.data.submissions
          .filter((submission) => submission.status === 'SUBMITTED')
          .sort((a, b) => b.round - a.round)[0]
      : undefined

  return (
    <section className="fl-card fl-section fl-stack" aria-label="Proof">
      <h2 className="fl-card__title">The proof</h2>
      {proof.status === 'loading' && <p>Loading the proof...</p>}
      {proof.status === 'error' && <p className="fl-hint">The proof could not be loaded.</p>}
      {proof.status === 'ready' && !latest && (
        <p className="fl-hint">No proof was submitted for this campaign.</p>
      )}
      {latest && (
        <>
          <p className="fl-hint">
            Version {latest.round}, sent {formatWhen(latest.submittedAt)}
          </p>
          <ProofVersion submission={latest} />
        </>
      )}
    </section>
  )
}
