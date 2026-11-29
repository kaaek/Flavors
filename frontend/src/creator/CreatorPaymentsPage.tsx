import { useCallback } from 'react'
import { Link, useParams } from 'react-router-dom'
import {
  listCreatorCampaigns,
  getCreatorCampaign,
  escrowLabel,
  type Campaign,
  type CreatorCampaignSummary,
} from '../api/campaigns'
import { getEscrow, type Escrow } from '../api/payments'
import { useFetchWith } from '../layout/useFetch'
import { formatUSD } from '../lib/money'

export function CreatorPaymentsPage() {
  const campaigns = useFetchWith<CreatorCampaignSummary[]>(listCreatorCampaigns)

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>My payments</h1>
          <p>Track your campaign payments and escrow status.</p>
        </div>
      </header>

      {campaigns.status === 'loading' && <p>Loading your campaigns...</p>}

      {campaigns.status === 'error' && (
        <p className="fl-alert fl-alert--danger" role="alert">
          Could not load your campaigns.
        </p>
      )}

      {campaigns.status === 'ready' && campaigns.data.length === 0 && (
        <div className="fl-card fl-empty">
          <h2>No campaigns yet</h2>
        </div>
      )}

      {campaigns.status === 'ready' && campaigns.data.length > 0 && (
        <div className="fl-tablewrap">
          <table className="fl-table">
            <thead>
              <tr>
                <th scope="col">Campaign</th>
                <th scope="col">Brand</th>
                <th scope="col">Agreed amount</th>
                <th scope="col">Escrow status</th>
                <th scope="col">Details</th>
              </tr>
            </thead>

            <tbody>
              {campaigns.data.map((campaign) => (
                <CampaignPaymentRow key={campaign.id} campaign={campaign} />
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  )
}

function CampaignPaymentRow({ campaign }: { campaign: CreatorCampaignSummary }) {
  const load = useCallback(() => getCreatorCampaign(campaign.id), [campaign.id])

  const result = useFetchWith<Campaign>(load)

  let status = 'Loading...'

  if (result.status === 'error') {
    status = 'Unavailable'
  }

  if (result.status === 'ready') {
    const escrow = result.data.escrowStatus

    status = escrow === null || escrow === 'PENDING' ? 'Awaiting payment' : escrowLabel[escrow]
  }

  return (
    <tr>
      <td>{campaign.name}</td>
      <td>{campaign.brandName}</td>
      <td>{campaign.agreedPriceCents === null ? '—' : formatUSD(campaign.agreedPriceCents)}</td>
      <td>{status}</td>
      <td>
        <Link className="fl-btn fl-btn--outline fl-btn--sm" to={`/creator/payments/${campaign.id}`}>
          View payment
        </Link>
      </td>
    </tr>
  )
}

export function CreatorPaymentDetailPage() {
  const { id } = useParams()

  return <CreatorPaymentDetail key={id} campaignId={Number(id)} />
}

function CreatorPaymentDetail({ campaignId }: { campaignId: number }) {
  const load = useCallback(() => getCreatorCampaign(campaignId), [campaignId])

  const campaign = useFetchWith<Campaign>(load)

  if (campaign.status === 'loading') {
    return <p>Loading payment...</p>
  }

  if (campaign.status === 'error') {
    return (
      <div className="fl-stack">
        <p role="alert">Could not load this campaign payment.</p>

        <Link to="/creator/payments">Back to payments</Link>
      </div>
    )
  }

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>{campaign.data.name}</h1>
          <p>Campaign payment details</p>
        </div>
      </header>

      {campaign.data.escrowStatus === null ? (
        <section className="fl-card fl-section">
          <h2>Payment status</h2>
          <p>Awaiting payment</p>
        </section>
      ) : (
        <CreatorEscrowDetails campaignId={campaignId} />
      )}

      <Link className="fl-btn fl-btn--outline" to="/creator/payments">
        Back to payments
      </Link>
    </div>
  )
}

function CreatorEscrowDetails({ campaignId }: { campaignId: number }) {
  const load = useCallback(() => getEscrow('creator', campaignId), [campaignId])

  const result = useFetchWith<Escrow>(load)

  if (result.status === 'loading') {
    return <p>Loading escrow details...</p>
  }

  if (result.status === 'error') {
    return <p role="alert">Could not load escrow details.</p>
  }

  const escrow = result.data

  return (
    <section className="fl-card fl-section fl-stack">
      <h2>Payment status</h2>

      <dl className="fl-kv">
        <dt>Escrow status</dt>
        <dd>{escrow.status === 'PENDING' ? 'Awaiting payment' : escrowLabel[escrow.status]}</dd>

        <dt>Original payment</dt>
        <dd>{formatUSD(escrow.amountCents)}</dd>

        {escrow.status === 'RELEASED' && escrow.creatorNetCents !== null && (
          <>
            {escrow.feeCents !== null && (
              <>
                <dt>Flavors fee (15%)</dt>
                <dd>{formatUSD(escrow.feeCents)}</dd>
              </>
            )}

            <dt>Amount received</dt>
            <dd>{formatUSD(escrow.creatorNetCents)}</dd>
          </>
        )}
      </dl>

      {escrow.status === 'FROZEN' && <p>Funds are frozen pending dispute resolution.</p>}

      {escrow.status === 'REFUNDED' && <p>Payment refunded to the brand.</p>}

      {escrow.status === 'RELEASED' && escrow.simulated && (
        <p className="fl-hint">Simulation only — no real money was transferred.</p>
      )}
    </section>
  )
}
