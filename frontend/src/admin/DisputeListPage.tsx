import { Link } from 'react-router-dom'
import { listOpenDisputes } from '../api/disputes'
import { Icon } from '../layout/Icon'
import { useFetchWith } from '../layout/useFetch'
import { formatUSD } from '../lib/money'
import { formatWhen } from '../proof/dates'

/** FR-F8.4: the admin's list of open disputes, the oldest first (the one closest to its seven days). */
export function DisputeListPage() {
  const disputes = useFetchWith(listOpenDisputes)

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>Disputes</h1>
          <p>Open disputes wait for your decision on how the payment is shared.</p>
        </div>
      </header>

      {disputes.status === 'error' && (
        <div className="fl-alert fl-alert--danger" role="alert">
          <Icon name="alert" />
          <div>Could not load the disputes. Please try again.</div>
        </div>
      )}
      {disputes.status === 'ready' && disputes.data.length === 0 && (
        <p className="fl-card fl-section">No open disputes. All caught up.</p>
      )}
      {disputes.status === 'ready' && disputes.data.length > 0 && (
        <div className="fl-card fl-section fl-tablewrap">
          <table className="fl-table" aria-label="Open disputes">
            <thead>
              <tr>
                <th>Campaign</th>
                <th>Brand and creator</th>
                <th>Opened by</th>
                <th>Payment</th>
                <th>Evidence</th>
                <th>Decide by</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {disputes.data.map((dispute) => (
                <tr key={dispute.disputeId}>
                  <td>{dispute.campaignName}</td>
                  <td>
                    {dispute.brandName} and {dispute.creatorName ?? '—'}
                  </td>
                  <td>{dispute.origin === 'REJECTION' ? 'Rejected work' : 'Cancellation'}</td>
                  <td>{formatUSD(dispute.agreedPriceCents)}</td>
                  <td>{dispute.evidenceCount}</td>
                  <td>
                    {formatWhen(dispute.decisionDeadline)}
                    {dispute.overdue && <span className="fl-chip fl-chip--danger"> Overdue</span>}
                  </td>
                  <td>
                    <Link
                      className="fl-btn fl-btn--outline"
                      to={`/admin/disputes/${dispute.disputeId}`}
                    >
                      Review
                    </Link>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  )
}
