import { useCallback } from 'react'
import { Link, useParams, useSearchParams } from 'react-router-dom'
import { escrowLabel } from '../api/campaigns'
import {
  getCreatorPayment,
  listCreatorPayments,
  showsEscrow,
  type CreatorPayment,
  type Escrow,
  type PayoutStatus,
} from '../api/payments'
import { useFetchWith } from '../layout/useFetch'
import { formatUSD } from '../lib/money'
import { formatWhen } from '../proof/dates'

const payoutLabel: Record<PayoutStatus, string> = {
  AUTHORIZED: 'Authorized',
  SUBMITTED: 'Submitted, awaiting confirmation',
  UNKNOWN: 'Awaiting provider reconciliation',
  FAILED: 'Failed',
  CONFIRMED: 'Confirmed',
}

function describePayment({
  campaignStatus,
  escrow,
  cancellationRefundRequested,
  disputeDecided,
}: CreatorPayment) {
  const receivedOutsideEscrow = escrow?.status === 'PENDING' && escrow.chargeStatus === 'SUCCEEDED'
  const visibleEscrow =
    escrow && (receivedOutsideEscrow || showsEscrow(campaignStatus, escrow.status)) ? escrow : null
  let payment = campaignStatus === 'AWAITING_PAYMENT' ? 'Awaiting payment' : 'No payment'
  if (receivedOutsideEscrow) {
    payment = 'Payment received outside escrow'
  } else if (visibleEscrow?.status === 'PENDING') {
    payment = visibleEscrow.chargeStatus === 'FAILED' ? 'Payment failed' : 'Payment pending'
  } else if (visibleEscrow) {
    payment = escrowLabel[visibleEscrow.status]
  }

  const dispute =
    escrow?.settlementStatus === 'SETTLED'
      ? 'Dispute settled'
      : escrow?.settlementStatus === 'PENDING' || (campaignStatus === 'DISPUTED' && disputeDecided)
        ? 'Dispute decided, settlement pending'
        : campaignStatus === 'DISPUTED'
          ? 'Dispute open'
          : null

  const refundRequested =
    escrow?.status === 'HELD' && (cancellationRefundRequested || campaignStatus === 'REMOVED')
  const refund =
    escrow?.refundStatus === 'CONFIRMED' || escrow?.moneyOutcome === 'REFUNDED'
      ? 'Refund confirmed'
      : escrow?.refundRetrying
        ? 'Refund attempt failed, retry pending'
        : escrow?.refundStatus === 'AUTHORIZED' || refundRequested
          ? 'Refund pending'
          : null

  const payout = escrow?.payoutStatus ? payoutLabel[escrow.payoutStatus] : null
  const payoutConfirmed = escrow?.payoutStatus === 'CONFIRMED' || escrow?.status === 'RELEASED'

  return { payment, dispute, refund, payout, payoutConfirmed, visibleEscrow, receivedOutsideEscrow }
}

function netPayoutLabel(escrow: Escrow, confirmed: boolean) {
  if (!confirmed) return 'Expected net payout'
  return escrow.simulated ? 'Simulated net payout' : 'Amount received'
}

export function CreatorPaymentsPage() {
  const [search] = useSearchParams()
  const requestedPage = Number(search.get('page'))
  const page = Number.isSafeInteger(requestedPage) && requestedPage >= 0 ? requestedPage : 0

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>My payments</h1>
          <p>Track your campaign payments and escrow status.</p>
        </div>
      </header>
      <CreatorPaymentList key={page} page={page} />
    </div>
  )
}

function CreatorPaymentList({ page }: { page: number }) {
  const load = useCallback(() => listCreatorPayments(page), [page])
  const result = useFetchWith(load)

  if (result.status === 'loading') return <p>Loading your payments...</p>

  if (result.status === 'error') {
    return (
      <p className="fl-alert fl-alert--danger" role="alert">
        Could not load your payments.
      </p>
    )
  }

  const { content, totalElements, totalPages } = result.data
  if (totalElements === 0) {
    return (
      <div className="fl-card fl-empty">
        <h2>No payments yet</h2>
      </div>
    )
  }

  if (content.length === 0) {
    return (
      <p>
        This page is empty. <Link to="?page=0">Go to the first page</Link>
      </p>
    )
  }

  return (
    <>
      <div className="fl-tablewrap">
        <table className="fl-table">
          <thead>
            <tr>
              <th scope="col">Campaign</th>
              <th scope="col">Brand</th>
              <th scope="col">Payment amount</th>
              <th scope="col">Payment status</th>
              <th scope="col">Details</th>
            </tr>
          </thead>
          <tbody>
            {content.map((payment) => (
              <CampaignPaymentRow key={payment.campaignId} payment={payment} />
            ))}
          </tbody>
        </table>
      </div>
      {totalPages > 1 && (
        <nav className="fl-actions" aria-label="Payments pagination">
          {page > 0 && <Link to={`?page=${page - 1}`}>Previous</Link>}
          <span>
            Page {page + 1} of {totalPages}
          </span>
          {page + 1 < totalPages && <Link to={`?page=${page + 1}`}>Next</Link>}
        </nav>
      )}
    </>
  )
}

function CampaignPaymentRow({ payment }: { payment: CreatorPayment }) {
  const description = describePayment(payment)
  const escrow = description.visibleEscrow
  const amount =
    escrow?.amountCents ??
    (payment.campaignStatus === 'AWAITING_PAYMENT' ? payment.agreedPriceCents : null)
  return (
    <tr>
      <td>{payment.name}</td>
      <td>{payment.brandName}</td>
      <td>
        <div>{amount === null ? '—' : formatUSD(amount)}</div>
        {escrow && escrow.creatorNetCents !== null && (
          <div>
            {netPayoutLabel(escrow, description.payoutConfirmed)}{' '}
            {formatUSD(escrow.creatorNetCents)}
          </div>
        )}
        {!!escrow?.refundedCents && <div>Confirmed refund {formatUSD(escrow.refundedCents)}</div>}
      </td>
      <td>
        <div>{description.payment}</div>
        {description.dispute && <div>{description.dispute}</div>}
        {description.refund && description.payment !== 'Refunded' && (
          <div>{description.refund}</div>
        )}
        {description.payout && <div>Payout: {description.payout.toLowerCase()}</div>}
        {escrow?.payoutNeedsReview && <div>Payout requires manual review</div>}
      </td>
      <td>
        <Link
          className="fl-btn fl-btn--outline fl-btn--sm"
          to={`/creator/payments/${payment.campaignId}`}
        >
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
  const load = useCallback(() => getCreatorPayment(campaignId), [campaignId])
  const result = useFetchWith(load)

  if (result.status === 'loading') return <p>Loading payment...</p>

  return (
    <div className="fl-stack">
      {result.status === 'error' ? (
        <p role="alert">Could not load this campaign payment.</p>
      ) : (
        <>
          <header className="fl-pagehead">
            <div>
              <h1>{result.data.name}</h1>
              <p>{result.data.brandName}</p>
            </div>
          </header>
          <PaymentDetails payment={result.data} />
        </>
      )}
      <Link className="fl-btn fl-btn--outline" to="/creator/payments">
        Back to payments
      </Link>
    </div>
  )
}

function PaymentDetails({ payment }: { payment: CreatorPayment }) {
  const { campaignStatus, agreedPriceCents } = payment
  const description = describePayment(payment)
  const { visibleEscrow, receivedOutsideEscrow } = description
  const amountLabel = receivedOutsideEscrow
    ? 'Confirmed brand charge'
    : visibleEscrow?.status === 'PENDING'
      ? 'Expected payment'
      : 'Original escrow amount'

  return (
    <section className="fl-card fl-section fl-stack">
      <h2>Payment status</h2>
      <dl className="fl-kv">
        <dt>
          {visibleEscrow && visibleEscrow.status !== 'PENDING' ? 'Escrow status' : 'Payment status'}
        </dt>
        <dd>{description.payment}</dd>
        {description.dispute && (
          <>
            <dt>Dispute</dt>
            <dd>{description.dispute}</dd>
          </>
        )}
        {description.refund && (
          <>
            <dt>Refund status</dt>
            <dd>{description.refund}</dd>
          </>
        )}
        {visibleEscrow ? (
          <>
            <MoneyDetail label={amountLabel} cents={visibleEscrow.amountCents} />
            {visibleEscrow.refundedCents > 0 && (
              <MoneyDetail label="Confirmed refund" cents={visibleEscrow.refundedCents} />
            )}
            {visibleEscrow.refundStatus === 'AUTHORIZED' && (
              <MoneyDetail label="Authorized refund" cents={visibleEscrow.refundAmountCents} />
            )}
            <MoneyDetail
              label={
                description.payoutConfirmed
                  ? 'Creator gross allocation'
                  : 'Authorized creator gross allocation'
              }
              cents={visibleEscrow.creatorGrossCents}
            />
            <MoneyDetail
              label={description.payoutConfirmed ? 'Flavors fee' : 'Expected Flavors fee'}
              cents={visibleEscrow.feeCents}
            />
            <MoneyDetail
              label={netPayoutLabel(visibleEscrow, description.payoutConfirmed)}
              cents={visibleEscrow.creatorNetCents}
            />
            {description.payout && (
              <>
                <dt>Payout status</dt>
                <dd>{description.payout}</dd>
              </>
            )}
            {visibleEscrow.moneyOutcome === 'SPLIT' && (
              <>
                <dt>Confirmed outcome</dt>
                <dd>Split payment</dd>
              </>
            )}
            <DateDetail label="Funds held" value={visibleEscrow.heldAt} />
            <DateDetail label="Payout authorized" value={visibleEscrow.authorizedAt} />
            <DateDetail label="Payout submitted" value={visibleEscrow.submittedAt} />
            <DateDetail label="Payout confirmed" value={visibleEscrow.confirmedAt} />
          </>
        ) : (
          campaignStatus === 'AWAITING_PAYMENT' && (
            <MoneyDetail label="Agreed amount" cents={agreedPriceCents} />
          )
        )}
      </dl>
      {visibleEscrow?.payoutNeedsReview && <p role="alert">Payout requires manual review.</p>}
      {visibleEscrow?.simulated && <p className="fl-hint">Payout confirmations are simulated.</p>}
      {visibleEscrow?.collectionSimulated && (
        <p className="fl-hint">Demo checkout. Payment and refund confirmations are simulated.</p>
      )}
    </section>
  )
}

function MoneyDetail({ label, cents }: { label: string; cents: number | null }) {
  if (cents === null) return null
  return (
    <>
      <dt>{label}</dt>
      <dd>{formatUSD(cents)}</dd>
    </>
  )
}

function DateDetail({ label, value }: { label: string; value: string | null }) {
  if (value === null) return null
  return (
    <>
      <dt>{label}</dt>
      <dd>{formatWhen(value)}</dd>
    </>
  )
}
