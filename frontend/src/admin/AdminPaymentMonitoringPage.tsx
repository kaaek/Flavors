import { useEffect, useState } from 'react'
import { statusLabel, type CampaignStatus } from '../api/campaigns'
import { apiFetch } from '../api/client'
import { CampaignStatusChip } from '../brand/CampaignStatusChip'
import { Pager } from '../layout/Pager'
import { formatUSD } from '../lib/money'
import { formatWhen } from '../proof/dates'

const statusLabels = {
  AWAITING_PAYMENT: 'Awaiting payment',
  CHARGE_PENDING: 'Charge pending',
  CHARGE_FAILED: 'Charge failed',
  CHARGE_RECEIVED: 'Charge received outside escrow',
  PAYMENT_INCOMPLETE: 'Payment incomplete',
  HELD: 'Escrow held',
  FROZEN: 'Escrow frozen',
  CANCELLED: 'Campaign cancelled',
  DISPUTED: 'Campaign disputed',
  REFUND_PENDING: 'Refund pending',
  REFUNDED: 'Fully refunded',
  PAYOUT_PENDING: 'Payout pending',
  PAYOUT_UNKNOWN: 'Payout status unknown',
  PAYOUT_FAILED: 'Payout failed',
  PAYOUT_CONFIRMED: 'Payout confirmed',
  RELEASED: 'Fully released',
  SETTLEMENT_PENDING: 'Dispute settlement pending',
  SPLIT: 'Split settlement complete',
  NEEDS_REVIEW: 'Needs manual review',
}

const escrowLabels = {
  PENDING: 'Pending',
  HELD: 'Held',
  FROZEN: 'Frozen',
  RELEASED: 'Released',
  REFUNDED: 'Refunded',
}
const payoutLabels = {
  AUTHORIZED: 'Authorized',
  SUBMITTED: 'Submitted',
  UNKNOWN: 'Provider confirmation unknown',
  FAILED: 'Failed',
  CONFIRMED: 'Confirmed',
}
const outcomeLabels = {
  RELEASED: 'Fully released',
  REFUNDED: 'Fully refunded',
  SPLIT: 'Split settlement',
}
const disputeLabels = { OPEN: 'Open', DECIDED: 'Decided' }
const cancellationLabels = {
  NO_CHARGE: 'No charge at cancellation',
  FULL_REFUND: 'Full refund requested',
  DISPUTE_OPENED: 'Dispute opened',
}
const transactionTypes = { CHARGE: 'Payment charge', RELEASE: 'Creator payout', REFUND: 'Refund' }
const transactionStatuses = { PENDING: 'Pending', SUCCEEDED: 'Succeeded', FAILED: 'Failed' }

interface PaymentRow {
  campaignId: number
  campaignName: string
  brandName: string
  creatorName: string
  campaignStatus: CampaignStatus
  moneyOutcome: keyof typeof outcomeLabels | null
  disputeStatus: keyof typeof disputeLabels | null
  cancellationOutcome: keyof typeof cancellationLabels | null
  expectedAmountCents: number | null
  paymentStatus: keyof typeof statusLabels
  awaitingPayment: boolean
  refundPending: boolean
  settlementPending: boolean
  escrow: {
    escrowStatus: keyof typeof escrowLabels
    amountCents: number
    latestChargeStatus: keyof typeof transactionStatuses | null
    payoutStatus: keyof typeof payoutLabels | null
    payoutRetryable: boolean
    needsReview: boolean
    payoutAmountCents: number | null
    paidOutCents: number
    refundedCents: number
    refunds: {
      authorizedCount: number
      confirmedCount: number
      authorizedCents: number
      confirmedCents: number
      retryPending: boolean
      needsAttention: boolean
      attempts: number | null
      lastErrorCode: string | null
      authorizedAt: string | null
    }
    settlement: {
      creatorSharePercent: number
      creatorNetCents: number
      refundCents: number
      settledAt: string | null
    } | null
  } | null
}

interface TransactionView {
  id: number
  type: keyof typeof transactionTypes
  status: keyof typeof transactionStatuses
  amountCents: number
  createdAt: string
}

interface ResultPage<T> {
  content: T[]
  page: number
  size: number
  totalElements: number
  totalPages: number
}

interface PaymentDetail {
  payment: PaymentRow
  history: ResultPage<TransactionView>
}

function useMonitoringQuery<T>(path: string | null, refresh: number) {
  const [result, setResult] = useState<{ path: string; data?: T; error?: boolean }>()
  useEffect(() => {
    if (path === null) return
    let active = true
    void apiFetch<T>(path).then(
      (data) => {
        if (active) setResult({ path, data })
      },
      () => {
        if (active) {
          setResult((previous) => ({
            path,
            data: previous?.path === path ? previous.data : undefined,
            error: true,
          }))
        }
      },
    )
    return () => {
      active = false
    }
  }, [path, refresh])
  return result?.path === path ? result : undefined
}

function PaymentAmounts({ payment }: { payment: PaymentRow }) {
  const { escrow, expectedAmountCents } = payment
  if (escrow) return <>{formatUSD(escrow.amountCents)} recorded escrow</>
  if (expectedAmountCents !== null) return <>{formatUSD(expectedAmountCents)} expected</>
  return <>—</>
}

function chargeReceivedWhileCampaignAwaitsPayment(payment: PaymentRow) {
  return payment.campaignStatus === 'AWAITING_PAYMENT' && !payment.awaitingPayment
}

function PaymentFacts({ payment }: { payment: PaymentRow }) {
  const { escrow, moneyOutcome, disputeStatus, cancellationOutcome } = payment
  const refunds = escrow?.refunds
  const settlement = escrow?.settlement
  return (
    <dl className="fl-kv">
      <dt>Brand</dt>
      <dd>{payment.brandName}</dd>
      <dt>Creator</dt>
      <dd>{payment.creatorName}</dd>
      <dt>Campaign status</dt>
      <dd>
        {chargeReceivedWhileCampaignAwaitsPayment(payment)
          ? 'Payment received'
          : statusLabel[payment.campaignStatus]}
      </dd>
      <dt>Payment status</dt>
      <dd>{statusLabels[payment.paymentStatus]}</dd>
      {moneyOutcome && (
        <>
          <dt>Confirmed campaign outcome</dt>
          <dd>{outcomeLabels[moneyOutcome]}</dd>
        </>
      )}
      {cancellationOutcome && (
        <>
          <dt>Cancellation decision</dt>
          <dd>{cancellationLabels[cancellationOutcome]}</dd>
        </>
      )}
      {disputeStatus && (
        <>
          <dt>Dispute</dt>
          <dd>{disputeLabels[disputeStatus]}</dd>
        </>
      )}
      {payment.settlementPending || settlement ? (
        <>
          <dt>Dispute settlement</dt>
          <dd>{settlement?.settledAt ? 'Complete' : 'Pending'}</dd>
        </>
      ) : null}
      {settlement && (
        <>
          <dt>Decided settlement</dt>
          <dd>
            {settlement.creatorSharePercent}% creator share ·{' '}
            {formatUSD(settlement.creatorNetCents)} creator payout ·{' '}
            {formatUSD(settlement.refundCents)} refund
          </dd>
        </>
      )}
      <dt>Escrow status</dt>
      <dd>{escrow ? escrowLabels[escrow.escrowStatus] : 'No escrow recorded'}</dd>
      <dt>{escrow ? 'Recorded escrow amount' : 'Expected campaign amount'}</dt>
      <dd>
        {escrow
          ? formatUSD(escrow.amountCents)
          : payment.expectedAmountCents === null
            ? '—'
            : formatUSD(payment.expectedAmountCents)}
      </dd>
      {escrow?.latestChargeStatus && (
        <>
          <dt>Latest charge attempt</dt>
          <dd>{transactionStatuses[escrow.latestChargeStatus]}</dd>
        </>
      )}
      {escrow?.payoutStatus && (
        <>
          <dt>Payout operation</dt>
          <dd>
            {payoutLabels[escrow.payoutStatus]}
            {escrow.payoutAmountCents !== null && <> · {formatUSD(escrow.payoutAmountCents)}</>}
            {escrow.payoutStatus === 'FAILED' && escrow.payoutRetryable && ' · Retry scheduled'}
          </dd>
        </>
      )}
      {escrow && escrow.paidOutCents > 0 && (
        <>
          <dt>Paid to creator</dt>
          <dd>{formatUSD(escrow.paidOutCents)}</dd>
        </>
      )}
      {payment.refundPending && (
        <>
          <dt>Pending refund</dt>
          <dd>
            {refunds?.authorizedCount
              ? `${formatUSD(refunds.authorizedCents)} authorized${refunds.retryPending ? ' · Waiting to retry' : ''}`
              : 'Requested by campaign · No refund operation recorded'}
          </dd>
        </>
      )}
      {refunds?.needsAttention && (
        <>
          <dt>Stuck refund</dt>
          <dd>
            Needs attention · {refunds.attempts} failed attempts
            {refunds.lastErrorCode && <> · Last error {refunds.lastErrorCode}</>}
            {refunds.authorizedAt && <> · Authorized {formatWhen(refunds.authorizedAt)}</>}
          </dd>
        </>
      )}
      {escrow && escrow.refundedCents > 0 && (
        <>
          <dt>Confirmed refunds</dt>
          <dd>{formatUSD(escrow.refundedCents)}</dd>
        </>
      )}
      {escrow?.needsReview && (
        <>
          <dt>Manual review</dt>
          <dd>Needs manual review</dd>
        </>
      )}
    </dl>
  )
}

function PaymentPager<T>({
  result,
  onPage,
}: {
  result: ResultPage<T>
  onPage: (page: number) => void
}) {
  if (result.totalElements === 0 && result.page === 0) return null
  if (result.page >= result.totalPages) {
    return (
      <button
        type="button"
        className="fl-btn fl-btn--outline"
        onClick={() => onPage(Math.max(0, result.totalPages - 1))}
      >
        Back to available results
      </button>
    )
  }
  return (
    <Pager page={result.page} size={result.size} total={result.totalElements} onPage={onPage} />
  )
}

export function AdminPaymentMonitoringPage() {
  const [page, setPage] = useState(0)
  const [status, setStatus] = useState('')
  const [selection, setSelection] = useState<{ campaignId: number; page: number } | null>(null)
  const [refresh, setRefresh] = useState(0)
  useEffect(() => {
    const timer = window.setInterval(() => setRefresh((tick) => tick + 1), 30_000)
    return () => window.clearInterval(timer)
  }, [])

  const query = new URLSearchParams({ page: String(page) })
  if (status) query.set('status', status)
  const list = useMonitoringQuery<ResultPage<PaymentRow>>(`/api/admin/payments?${query}`, refresh)
  const detail = useMonitoringQuery<PaymentDetail>(
    selection ? `/api/admin/payments/${selection.campaignId}?page=${selection.page}` : null,
    refresh,
  )

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <h1>Payment monitoring</h1>
      </header>

      <section className="fl-card fl-section fl-stack" aria-label="Campaign payments">
        <label>
          Filter by status{' '}
          <select
            value={status}
            onChange={(event) => {
              setStatus(event.target.value)
              setPage(0)
              setSelection(null)
            }}
          >
            <option value="">All statuses</option>
            {Object.entries(statusLabels).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
        </label>

        {list?.error && <p role="alert">Could not load campaign payments.</p>}
        {!list && <p role="status">Loading payments…</p>}
        {list?.data && (
          <>
            {list.data.content.length === 0 ? (
              <p>No campaign payments found on this page.</p>
            ) : (
              <div className="fl-tablewrap">
                <table className="fl-table" aria-label="Campaign payments">
                  <thead>
                    <tr>
                      <th>Campaign</th>
                      <th>Brand and creator</th>
                      <th>Campaign status</th>
                      <th>Payment</th>
                      <th>Amount</th>
                      <th>Details</th>
                    </tr>
                  </thead>
                  <tbody>
                    {list.data.content.map((payment) => (
                      <tr key={payment.campaignId}>
                        <td>{payment.campaignName}</td>
                        <td>
                          {payment.brandName} · {payment.creatorName}
                        </td>
                        <td>
                          {chargeReceivedWhileCampaignAwaitsPayment(payment) ? (
                            <span className="fl-chip fl-chip--warning">Payment received</span>
                          ) : (
                            <CampaignStatusChip status={payment.campaignStatus} />
                          )}
                        </td>
                        <td>
                          {statusLabels[payment.paymentStatus]}
                          {payment.escrow?.needsReview && <div>Needs manual review</div>}
                        </td>
                        <td>
                          <PaymentAmounts payment={payment} />
                        </td>
                        <td>
                          <button
                            type="button"
                            className="fl-btn fl-btn--outline fl-btn--sm"
                            aria-label={`View payment for ${payment.campaignName}`}
                            onClick={() =>
                              setSelection({ campaignId: payment.campaignId, page: 0 })
                            }
                          >
                            View
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
            <PaymentPager
              result={list.data}
              onPage={(next) => {
                setPage(next)
                setSelection(null)
              }}
            />
          </>
        )}
      </section>

      {selection && (
        <section className="fl-card fl-section fl-stack" aria-label="Payment details">
          {detail?.error && <p role="alert">Could not load payment details.</p>}
          {!detail && <p role="status">Loading payment details…</p>}
          {detail?.data && (
            <>
              <h2>{detail.data.payment.campaignName}</h2>
              <PaymentFacts payment={detail.data.payment} />
              <h3>Payment history</h3>
              {detail.data.history.content.length === 0 ? (
                <p>No transactions on this page.</p>
              ) : (
                <div className="fl-tablewrap">
                  <table className="fl-table" aria-label="Payment history">
                    <thead>
                      <tr>
                        <th>Transaction</th>
                        <th>Type</th>
                        <th>Status</th>
                        <th>Amount</th>
                        <th>Date</th>
                      </tr>
                    </thead>
                    <tbody>
                      {detail.data.history.content.map((transaction) => (
                        <tr key={transaction.id}>
                          <td>{transaction.id}</td>
                          <td>{transactionTypes[transaction.type]}</td>
                          <td>{transactionStatuses[transaction.status]}</td>
                          <td>{formatUSD(transaction.amountCents)}</td>
                          <td>{formatWhen(transaction.createdAt)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
              <PaymentPager
                result={detail.data.history}
                onPage={(next) => setSelection({ ...selection, page: next })}
              />
            </>
          )}
        </section>
      )}
    </div>
  )
}
