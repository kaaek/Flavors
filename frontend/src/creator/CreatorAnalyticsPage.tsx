import { useEffect, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import type { Campaign } from '../api/campaigns'
import { apiFetch } from '../api/client'
import { CampaignStatusChip } from '../brand/CampaignStatusChip'
import { Icon } from '../layout/Icon'
import { LOCALE } from '../lib/locale'
import { formatUSD } from '../lib/money'

interface CampaignSummary {
  id: number
  name: string
  status: Campaign['status']
}

interface CampaignAnalytics {
  status: Campaign['status']
  engagement: { views: number; likes: number; comments: number; shares: number }
  results?: {
    redemptions: number
    revenueCents: number
    roiPercent: number | null
    refunded?: boolean
  }
}

type AnalyticsState<T> = { status: 'loading' } | { status: 'error' } | { status: 'ready'; data: T }

const ANALYTICS = '/api/creator/campaigns'
const REFRESH_MS = 30_000
const countFormat = new Intl.NumberFormat(LOCALE)
const percentFormat = new Intl.NumberFormat(LOCALE, { style: 'percent', maximumFractionDigits: 1 })

function useAnalytics<T>(path: string): AnalyticsState<T> {
  const [state, setState] = useState<AnalyticsState<T>>({ status: 'loading' })
  useEffect(() => {
    let cancelled = false
    let pending = false
    async function load() {
      if (pending) return
      pending = true
      try {
        const data = await apiFetch<T>(path)
        if (!cancelled) setState({ status: 'ready', data })
      } catch {
        if (!cancelled) setState({ status: 'error' })
      } finally {
        pending = false
      }
    }
    function refreshWhenVisible() {
      if (!document.hidden) void load()
    }
    void load()
    const timer = window.setInterval(refreshWhenVisible, REFRESH_MS)
    document.addEventListener('visibilitychange', refreshWhenVisible)
    return () => {
      cancelled = true
      window.clearInterval(timer)
      document.removeEventListener('visibilitychange', refreshWhenVisible)
    }
  }, [path])
  return state
}

function Stat({ label, value }: { label: string; value: string }) {
  return (
    <div className="fl-stat">
      <div className="fl-stat__label">{label}</div>
      <div className="fl-stat__value">{value}</div>
    </div>
  )
}

function CampaignResults({ campaign }: { campaign: CampaignSummary }) {
  const analytics = useAnalytics<CampaignAnalytics>(`${ANALYTICS}/${campaign.id}/analytics`)
  const completed = analytics.status === 'ready' && analytics.data.status === 'COMPLETED'
  const verified = completed && (analytics.data.results?.redemptions ?? 0) > 0
  return (
    <section className="fl-card fl-section fl-stack" aria-label="Campaign results">
      <header className="fl-pagehead">
        <h2 className="fl-card__title">{campaign.name}</h2>
        <div className="fl-row">
          <CampaignStatusChip
            status={analytics.status === 'ready' ? analytics.data.status : campaign.status}
          />
          {verified && (
            <span className="fl-verified">
              <Icon name="check-circle" /> Verified
            </span>
          )}
        </div>
      </header>
      {analytics.status === 'loading' && <p aria-busy="true">Loading campaign results…</p>}
      {analytics.status === 'error' && (
        <p className="fl-alert fl-alert--danger" role="alert">
          Could not load campaign results. Refreshing automatically.
        </p>
      )}
      {analytics.status === 'ready' && (
        <>
          {analytics.data.results && (
            <div className="fl-stats">
              <Stat
                label="Redemptions"
                value={countFormat.format(analytics.data.results.redemptions)}
              />
              <Stat
                label="Attributed revenue"
                value={formatUSD(analytics.data.results.revenueCents)}
              />
              <Stat
                label="ROI"
                value={
                  analytics.data.results.roiPercent === null
                    ? '—'
                    : percentFormat.format(analytics.data.results.roiPercent / 100)
                }
              />
            </div>
          )}
          {analytics.data.results?.refunded && (
            <p>This campaign was refunded, so no ROI is calculated.</p>
          )}
          <h3>Engagement</h3>
          <div className="fl-stats">
            <Stat label="Views" value={countFormat.format(analytics.data.engagement.views)} />
            <Stat label="Likes" value={countFormat.format(analytics.data.engagement.likes)} />
            <Stat label="Comments" value={countFormat.format(analytics.data.engagement.comments)} />
            <Stat label="Shares" value={countFormat.format(analytics.data.engagement.shares)} />
          </div>
          {completed && (
            <div>
              <Link className="fl-btn fl-btn--outline" to="/creator/portfolio">
                Manage portfolio
              </Link>
            </div>
          )}
        </>
      )}
    </section>
  )
}

export function CreatorAnalyticsPage() {
  const [params] = useSearchParams()
  const selectedId = params.get('campaign')
  const completedOnly = params.get('view') === 'completed'
  const campaigns = useAnalytics<CampaignSummary[]>(`${ANALYTICS}/analytics`)
  const visibleCampaigns =
    campaigns.status === 'ready'
      ? campaigns.data.filter((campaign) => !completedOnly || campaign.status === 'COMPLETED')
      : []
  const selected = visibleCampaigns.find((campaign) => String(campaign.id) === selectedId)

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <h1>Campaign analytics</h1>
      </header>
      <nav className="fl-row" aria-label="Campaign analytics views">
        <Link
          className={`fl-btn fl-btn--${completedOnly ? 'outline' : 'primary'}`}
          to={{ search: '' }}
          aria-current={completedOnly ? undefined : 'page'}
        >
          All campaigns
        </Link>
        <Link
          className={`fl-btn fl-btn--${completedOnly ? 'primary' : 'outline'}`}
          to="?view=completed"
          aria-current={completedOnly ? 'page' : undefined}
        >
          Completed campaigns
        </Link>
      </nav>
      {campaigns.status === 'loading' && <p aria-busy="true">Loading campaigns…</p>}
      {campaigns.status === 'error' && (
        <p className="fl-alert fl-alert--danger" role="alert">
          Could not load your campaigns. Refreshing automatically.
        </p>
      )}
      {campaigns.status === 'ready' && (
        <>
          {visibleCampaigns.length === 0 ? (
            <p className="fl-card fl-empty">
              {completedOnly ? 'No completed campaigns yet.' : 'No campaigns yet.'}
            </p>
          ) : (
            <div className="fl-tablewrap">
              <table className="fl-table">
                <thead>
                  <tr>
                    <th scope="col">Campaign</th>
                    <th scope="col">Status</th>
                  </tr>
                </thead>
                <tbody>
                  {visibleCampaigns.map((campaign) => (
                    <tr key={campaign.id}>
                      <td>
                        <Link
                          to={`?${completedOnly ? 'view=completed&' : ''}campaign=${campaign.id}`}
                          aria-current={String(campaign.id) === selectedId ? 'true' : undefined}
                        >
                          {campaign.name}
                        </Link>
                      </td>
                      <td>
                        <CampaignStatusChip status={campaign.status} />
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          {selected && <CampaignResults key={selected.id} campaign={selected} />}
          {selectedId && !selected && (
            <p className="fl-alert fl-alert--danger" role="alert">
              Campaign not found.
            </p>
          )}
        </>
      )}
    </div>
  )
}
