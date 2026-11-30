import { useCallback, useEffect, useId, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import {
  getBrandCampaignAnalytics,
  listBrandCampaignAnalytics,
  type BrandCampaignAnalytics,
  type BrandCampaignListItem,
} from '../api/brandAnalytics'
import { escrowLabel, type CampaignStatus, type EscrowStatus } from '../api/campaigns'
import { ApiError } from '../api/client'
import {
  getOffer,
  offerStateHint,
  offerStateLabel,
  offerStateTone,
  type Offer,
} from '../api/offers'
import { getEscrow, showsEscrow, type Escrow } from '../api/payments'
import { Icon } from '../layout/Icon'
import { LOCALE } from '../lib/locale'
import { formatUSD } from '../lib/money'
import { formatDay, formatWhen } from '../proof/dates'
import { CampaignStatusChip } from './CampaignStatusChip'
import './campaigns.css'

const REFRESH_MS = 30_000
const countFormat = new Intl.NumberFormat(LOCALE)
const percentFormat = new Intl.NumberFormat(LOCALE, { style: 'percent', maximumFractionDigits: 1 })

/** '—' is the agreed empty value: ROI and cost per redemption have none before the first redemption. */
const roiText = (roiPercent: number | null) =>
  roiPercent === null ? '—' : percentFormat.format(roiPercent / 100)
const centsOrDash = (cents: number | null) => (cents === null ? '—' : formatUSD(cents))

const escrowTone: Record<EscrowStatus, 'neutral' | 'info' | 'success' | 'warning'> = {
  PENDING: 'warning',
  HELD: 'info',
  RELEASED: 'success',
  FROZEN: 'warning',
  REFUNDED: 'neutral',
}

interface Polled<T> {
  data?: T
  /** The HTTP status of the last failed load (0 when the server could not be reached), or null. */
  error: number | null
  retry: () => void
}

/**
 * Loads now, then again every 30 seconds while the tab is visible and when the brand comes back to it, so a new
 * redemption shows within a minute (UC-F13.1). A failed refresh keeps the last figures on screen.
 */
function usePolled<T>(load: () => Promise<T>): Polled<T> {
  const [state, setState] = useState<{ data?: T; error: number | null }>({ error: null })
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    let cancelled = false
    let pending = false
    async function refresh() {
      if (pending) return
      pending = true
      try {
        const data = await load()
        if (!cancelled) setState({ data, error: null })
      } catch (error) {
        const status = error instanceof ApiError ? error.status : 0
        if (!cancelled) setState((previous) => ({ data: previous.data, error: status }))
      } finally {
        pending = false
      }
    }
    function refreshWhenVisible() {
      if (!document.hidden) void refresh()
    }
    void refresh()
    const timer = window.setInterval(refreshWhenVisible, REFRESH_MS)
    document.addEventListener('visibilitychange', refreshWhenVisible)
    return () => {
      cancelled = true
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', refreshWhenVisible)
    }
  }, [load, attempt])
  const retry = useCallback(() => {
    setState((previous) => ({ data: previous.data, error: null }))
    setAttempt((n) => n + 1)
  }, [])
  return { ...state, retry }
}

/**
 * The escrow and the offer come from their own endpoints. They are read again only when the campaign's status
 * changes, as that is when they change. A failed or empty answer just hides the block.
 */
function usePaymentAndOffer(campaignId: number, status: CampaignStatus | undefined) {
  const [escrow, setEscrow] = useState<Escrow | null>(null)
  const [offer, setOffer] = useState<Offer | null>(null)
  useEffect(() => {
    if (status === undefined) return
    let cancelled = false
    getEscrow('brand', campaignId)
      .then((fresh) => {
        const valid = fresh?.campaignId === campaignId && Object.hasOwn(escrowLabel, fresh.status)
        if (!cancelled) setEscrow(valid ? fresh : null)
      })
      .catch(() => !cancelled && setEscrow(null))
    getOffer(campaignId)
      .then((fresh) => {
        const valid = fresh !== null && Object.hasOwn(offerStateLabel, fresh.state)
        if (!cancelled) setOffer(valid ? fresh : null)
      })
      .catch(() => !cancelled && setOffer(null))
    return () => {
      cancelled = true
    }
  }, [campaignId, status])
  return { escrow, offer }
}

function Stat({
  label,
  value,
  note,
  highlight = false,
}: {
  label: string
  value: string
  note?: string
  highlight?: boolean
}) {
  return (
    <div className={highlight ? 'fl-stat fl-stat--highlight' : 'fl-stat'}>
      <div className="fl-stat__label">{label}</div>
      <div className={value === '—' ? 'fl-stat__value is-empty' : 'fl-stat__value'}>{value}</div>
      {note && <div className="fl-stat__note">{note}</div>}
    </div>
  )
}

function ResultTiles({ analytics }: { analytics: BrandCampaignAnalytics }) {
  const { results, agreedPriceCents } = analytics
  const discounts = formatUSD(results.discountCents)
  // What was paid for the creator after any refund or dispute split: the cost without the discounts.
  const creatorPaid = formatUSD(results.costCents - results.discountCents)
  return (
    <div className="fl-stats" role="group" aria-label="Results">
      <Stat label="Redemptions" value={countFormat.format(results.redemptions)} />
      <Stat label="Revenue" value={formatUSD(results.revenueCents)} note="Bills before discount" />
      <Stat
        label="Cost"
        value={formatUSD(results.costCents)}
        note={
          agreedPriceCents === null
            ? `Includes ${discounts} in discounts`
            : `${creatorPaid} creator + ${discounts} discounts`
        }
      />
      <Stat
        label="ROI"
        value={roiText(results.roiPercent)}
        note={
          results.refunded
            ? 'This campaign was refunded, so no ROI is calculated.'
            : results.roiPercent === null
              ? 'Shows once a diner redeems.'
              : 'Revenue minus cost, over cost'
        }
        highlight={results.roiPercent !== null}
      />
      <Stat label="Cost per redemption" value={centsOrDash(results.costPerRedemptionCents)} />
      <Stat label="QR codes issued" value={countFormat.format(results.qrCodesIssued)} />
    </div>
  )
}

function EngagementBlock({ engagement }: { engagement: BrandCampaignAnalytics['engagement'] }) {
  const lastUpdated = engagement.lastUpdatedAt
    ? `Last updated ${formatWhen(engagement.lastUpdatedAt)}.`
    : 'No figures were read before it was disconnected.'
  return (
    <>
      <h3>Engagement</h3>
      <div className="fl-stats" role="group" aria-label="Engagement">
        <Stat label="Views" value={countFormat.format(engagement.views)} />
        <Stat label="Likes" value={countFormat.format(engagement.likes)} />
        <Stat label="Comments" value={countFormat.format(engagement.comments)} />
        <Stat label="Shares" value={countFormat.format(engagement.shares)} />
      </div>
      {!engagement.accountConnected ? (
        <div className="fl-alert fl-alert--warning" role="status">
          <Icon name="info" />
          <div>
            The creator&apos;s account is disconnected, so these are the last figures we read.{' '}
            {lastUpdated}
          </div>
        </div>
      ) : (
        engagement.lastUpdatedAt && (
          <p className="fl-hint">Last updated {formatWhen(engagement.lastUpdatedAt)}.</p>
        )
      )}
    </>
  )
}

function PaymentCard({ escrow }: { escrow: Escrow }) {
  const headingId = useId()
  return (
    <section className="fl-card" aria-labelledby={headingId}>
      <div className="fl-section">
        <h3 id={headingId}>Payment</h3>
        <dl className="fl-kv">
          <dt>Escrow</dt>
          <dd>
            <span className={`fl-chip fl-chip--${escrowTone[escrow.status]}`}>
              {escrowLabel[escrow.status]}
            </span>
          </dd>
          <dt>Amount</dt>
          <dd>{formatUSD(escrow.amountCents)}</dd>
          {escrow.heldAt && (
            <>
              <dt>Paid</dt>
              <dd>{formatWhen(escrow.heldAt)}</dd>
            </>
          )}
          {escrow.releasedAt && (
            <>
              <dt>Released</dt>
              <dd>{formatWhen(escrow.releasedAt)}</dd>
            </>
          )}
          {escrow.refundedCents > 0 && (
            <>
              <dt>Refunded to you</dt>
              <dd>{formatUSD(escrow.refundedCents)}</dd>
            </>
          )}
        </dl>
      </div>
    </section>
  )
}

function OfferCard({ campaignId, offer }: { campaignId: number; offer: Offer }) {
  const headingId = useId()
  return (
    <section className="fl-card" aria-labelledby={headingId}>
      <div className="fl-section">
        <h3 id={headingId}>Follower offer</h3>
        <dl className="fl-kv">
          <dt>State</dt>
          <dd>
            <span className={`fl-chip fl-chip--${offerStateTone[offer.state]}`}>
              {offerStateLabel[offer.state]}
            </span>
          </dd>
          <dt>Discount</dt>
          <dd>{offer.discountPercent}%</dd>
          <dt>Expires</dt>
          <dd>{formatDay(offer.expiresOn)}</dd>
        </dl>
        <p className="fl-hint">{offerStateHint[offer.state]}</p>
        <div>
          <Link
            className="fl-btn fl-btn--outline fl-btn--sm"
            to={`/brand/campaigns/${campaignId}/offer`}
          >
            View the offer
          </Link>
        </div>
      </div>
    </section>
  )
}

function BranchTable({ branches }: { branches: BrandCampaignAnalytics['branches'] }) {
  const headingId = useId()
  return (
    <section className="fl-stack" aria-labelledby={headingId}>
      <h3 id={headingId}>By branch</h3>
      {branches.length === 0 ? (
        <p className="fl-hint">No branch figures yet.</p>
      ) : (
        <div className="fl-tablewrap">
          <table className="fl-table" aria-labelledby={headingId}>
            <thead>
              <tr>
                <th scope="col">Branch</th>
                <th scope="col" className="num">
                  Redemptions
                </th>
                <th scope="col" className="num">
                  Revenue
                </th>
                <th scope="col" className="num">
                  Cost
                </th>
                <th scope="col" className="num">
                  Cost per redemption
                </th>
                <th scope="col" className="num">
                  ROI
                </th>
              </tr>
            </thead>
            <tbody>
              {branches.map((branch) => (
                <tr key={branch.branchId}>
                  <td>{branch.name ?? 'Unknown branch'}</td>
                  <td className="num">{countFormat.format(branch.redemptions)}</td>
                  <td className="num">{formatUSD(branch.revenueCents)}</td>
                  <td className="num">{formatUSD(branch.costCents)}</td>
                  <td className="num">{centsOrDash(branch.costPerRedemptionCents)}</td>
                  <td className="num">{roiText(branch.roiPercent)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}

function RedemptionTable({ analytics }: { analytics: BrandCampaignAnalytics }) {
  const headingId = useId()
  const shown = analytics.recentRedemptions.length
  const total = analytics.results.redemptions
  return (
    <section className="fl-stack" aria-labelledby={headingId}>
      <div className="fl-row fl-row--between">
        <h3 id={headingId}>Recent redemptions</h3>
        <span className="fl-muted">Phone numbers are masked.</span>
      </div>
      {shown === 0 ? (
        <p className="fl-hint">No redemptions yet.</p>
      ) : (
        <div className="fl-tablewrap">
          <table className="fl-table" aria-labelledby={headingId}>
            <thead>
              <tr>
                <th scope="col">Date and time</th>
                <th scope="col">Branch</th>
                <th scope="col">Diner</th>
                <th scope="col" className="num">
                  Bill
                </th>
                <th scope="col" className="num">
                  Discount
                </th>
              </tr>
            </thead>
            <tbody>
              {analytics.recentRedemptions.map((redemption, index) => (
                <tr key={`${redemption.redeemedAt}-${index}`}>
                  <td>{formatWhen(redemption.redeemedAt)}</td>
                  <td>{redemption.branchName ?? 'Unknown branch'}</td>
                  <td className="mask">{redemption.phone}</td>
                  <td className="num">{formatUSD(redemption.billCents)}</td>
                  <td className="num">{formatUSD(redemption.discountCents)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {shown > 0 && total > shown && (
        <p className="fl-hint">
          Showing the latest {countFormat.format(shown)} of {countFormat.format(total)}.
        </p>
      )}
    </section>
  )
}

function LoadError({
  status,
  hasData,
  onRetry,
}: {
  status: number
  hasData: boolean
  onRetry: () => void
}) {
  const text =
    status === 404
      ? 'Campaign not found. It may not be one of your campaigns.'
      : status === 503
        ? 'Campaign analytics are temporarily unavailable.'
        : 'Could not load the campaign results.'
  return (
    <div className="fl-alert fl-alert--danger" role="alert">
      <Icon name="alert" />
      <div className="fl-stack">
        <div>
          {text}{' '}
          {hasData
            ? 'The figures below are the last ones loaded.'
            : status !== 404 && 'Please try again in a moment.'}
        </div>
        <div className="fl-row">
          {status !== 404 && (
            <button className="fl-btn fl-btn--outline fl-btn--sm" type="button" onClick={onRetry}>
              Try again
            </button>
          )}
          {!hasData && (
            <Link className="fl-btn fl-btn--ghost fl-btn--sm" to="/brand/campaigns">
              Back to campaigns
            </Link>
          )}
        </div>
      </div>
    </div>
  )
}

function CampaignPerformance({ campaignId }: { campaignId: number }) {
  const load = useCallback(() => getBrandCampaignAnalytics(campaignId), [campaignId])
  const analytics = usePolled(load)
  const data = analytics.data
  const { escrow, offer } = usePaymentAndOffer(campaignId, data?.status)
  const showEscrow =
    data !== undefined && escrow !== null && showsEscrow(data.status, escrow.status)

  return (
    <section className="fl-stack" aria-label="Campaign results">
      {analytics.error !== null && (
        <LoadError
          status={analytics.error}
          hasData={data !== undefined}
          onRetry={analytics.retry}
        />
      )}
      {data === undefined && analytics.error === null && (
        <div className="fl-card" aria-busy="true" aria-label="Loading campaign results">
          <div className="fl-skel fl-skel--line" />
        </div>
      )}
      {data !== undefined && (
        <>
          <div className="fl-card fl-section fl-stack">
            <header className="fl-row fl-row--between">
              <div>
                <h2 className="fl-card__title">{data.name}</h2>
                <p className="fl-muted">
                  {data.creator ? `With ${data.creator.displayName}` : 'No creator yet'}
                </p>
              </div>
              <div className="fl-row">
                <CampaignStatusChip status={data.status} />
                <Link
                  className="fl-btn fl-btn--outline fl-btn--sm"
                  to={`/brand/campaigns/${campaignId}`}
                >
                  Open campaign
                </Link>
              </div>
            </header>
            <ResultTiles analytics={data} />
            <EngagementBlock engagement={data.engagement} />
          </div>
          {/* The two cards get the same height; each keeps its rows at the top in its own inner grid. */}
          {(showEscrow || offer) && (
            <div className="fl-stats fl-stats--wide">
              {showEscrow && <PaymentCard escrow={escrow} />}
              {offer && <OfferCard campaignId={campaignId} offer={offer} />}
            </div>
          )}
          <BranchTable branches={data.branches} />
          <RedemptionTable analytics={data} />
        </>
      )}
    </section>
  )
}

function CampaignGroup({
  title,
  empty,
  campaigns,
  selectedId,
}: {
  title: string
  empty: string
  campaigns: BrandCampaignListItem[]
  selectedId: number | null
}) {
  const headingId = useId()
  return (
    <section className="fl-stack" aria-labelledby={headingId}>
      <h2 id={headingId} className="fl-section-title">
        {title}
      </h2>
      {campaigns.length === 0 ? (
        <p className="fl-hint">{empty}</p>
      ) : (
        <div className="fl-tablewrap">
          <table className="fl-table" aria-labelledby={headingId}>
            <thead>
              <tr>
                <th scope="col">Campaign</th>
                <th scope="col">Creator</th>
                <th scope="col">Status</th>
              </tr>
            </thead>
            <tbody>
              {campaigns.map((campaign) => (
                <tr key={campaign.id}>
                  <td>
                    <Link
                      className="fl-link"
                      to={`?campaign=${campaign.id}`}
                      aria-current={campaign.id === selectedId ? 'true' : undefined}
                    >
                      {campaign.name}
                    </Link>
                  </td>
                  <td>{campaign.creatorName ?? '—'}</td>
                  <td>
                    <CampaignStatusChip status={campaign.status} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}

/**
 * The brand's campaign results (UC-F13.1): every campaign except drafts, split into current and past by the
 * server, and the figures of the one chosen in the address (?campaign=42), so a link can open it directly.
 */
export function BrandAnalyticsPage() {
  const [params] = useSearchParams()
  const requested = params.get('campaign')
  const selectedId =
    requested !== null && /^[1-9]\d{0,15}$/.test(requested) ? Number(requested) : null
  const campaigns = usePolled(listBrandCampaignAnalytics)
  const list = campaigns.data

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>Campaign performance</h1>
          <p>
            Choose a campaign to see its redemptions, revenue, cost and ROI. The figures refresh
            every 30 seconds.
          </p>
        </div>
      </header>

      {campaigns.error !== null && (
        <div className="fl-alert fl-alert--danger" role="alert">
          <Icon name="alert" />
          <div className="fl-stack">
            <div>
              {campaigns.error === 503
                ? 'Campaign analytics are temporarily unavailable.'
                : 'Could not load your campaigns.'}{' '}
              {list ? 'The list below may be out of date.' : 'Please try again in a moment.'}
            </div>
            <div>
              <button
                className="fl-btn fl-btn--outline fl-btn--sm"
                type="button"
                onClick={campaigns.retry}
              >
                Try again
              </button>
            </div>
          </div>
        </div>
      )}

      {list === undefined && campaigns.error === null && (
        <div className="fl-card" aria-busy="true" aria-label="Loading campaigns">
          <div className="fl-skel fl-skel--line" />
        </div>
      )}

      {list !== undefined && list.length === 0 && (
        <div className="fl-card fl-empty">
          <img
            className="fl-empty__art-img"
            src="/illustrations/spots/empty-campaigns.svg"
            alt=""
            aria-hidden="true"
          />
          <h2>No campaigns yet</h2>
          <p>Once you send a campaign to a creator, its results show here.</p>
          <Link className="fl-btn fl-btn--primary" to="/brand/campaigns">
            Go to campaigns
          </Link>
        </div>
      )}

      {list !== undefined && list.length > 0 && (
        <>
          <CampaignGroup
            title="Current"
            empty="No current campaigns."
            campaigns={list.filter((campaign) => !campaign.past)}
            selectedId={selectedId}
          />
          <CampaignGroup
            title="Past"
            empty="No past campaigns yet."
            campaigns={list.filter((campaign) => campaign.past)}
            selectedId={selectedId}
          />
        </>
      )}

      {selectedId !== null && <CampaignPerformance key={selectedId} campaignId={selectedId} />}
      {requested !== null && selectedId === null && (
        <div className="fl-alert fl-alert--danger" role="alert">
          <Icon name="alert" />
          <div>Campaign not found.</div>
        </div>
      )}
    </div>
  )
}
