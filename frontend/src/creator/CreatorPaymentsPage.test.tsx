import { act, fireEvent, render, screen, within } from '@testing-library/react'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import type { CreatorPayment, CreatorPaymentPage, Escrow } from '../api/payments'
import { CreatorPaymentDetailPage, CreatorPaymentsPage } from './CreatorPaymentsPage'

vi.mock('../api/client', () => ({ apiFetch: vi.fn() }))

const api = vi.mocked(apiFetch)
const timestamp = '2026-11-17T12:00:00Z'
const held: Escrow = {
  campaignId: 42,
  status: 'HELD',
  amountCents: 20003,
  heldAt: timestamp,
  releasedAt: null,
  updatedAt: timestamp,
  feeCents: null,
  creatorNetCents: null,
  payoutStatus: null,
  authorizationSource: null,
  authorizedAt: null,
  submittedAt: null,
  confirmedAt: null,
  simulated: null,
  payoutAvailable: true,
  payoutNeedsReview: false,
  creatorGrossCents: null,
  refundedCents: 0,
  moneyOutcome: null,
  chargeStatus: 'SUCCEEDED',
  refundStatus: null,
  refundAmountCents: null,
  refundRetrying: false,
  settlementStatus: null,
  collectionSimulated: false,
}
const authorized: Escrow = {
  ...held,
  creatorGrossCents: 20003,
  feeCents: 3000,
  creatorNetCents: 17003,
  payoutStatus: 'AUTHORIZED',
  authorizationSource: 'APPROVAL',
  authorizedAt: timestamp,
  simulated: false,
}
const released: Escrow = {
  ...authorized,
  status: 'RELEASED',
  moneyOutcome: 'RELEASED',
  payoutStatus: 'CONFIRMED',
  submittedAt: timestamp,
  confirmedAt: timestamp,
  releasedAt: timestamp,
}
const payment: CreatorPayment = {
  campaignId: 42,
  name: 'Summer campaign',
  brandName: 'Beirut Bakery',
  campaignStatus: 'ACTIVE',
  agreedPriceCents: 20003,
  cancellationRefundRequested: false,
  disputeDecided: false,
  escrow: held,
}

beforeEach(() => api.mockReset())

function openPayment(details: Partial<CreatorPayment> = {}) {
  api.mockResolvedValueOnce({ ...payment, ...details })
  openRoute('/creator/payments/42')
}

function openRoute(path: string, navigation = false) {
  render(
    <MemoryRouter initialEntries={[path]}>
      {navigation && <Link to="/creator/payments?page=1">Jump to page two</Link>}
      <Routes>
        <Route path="/creator/payments" element={<CreatorPaymentsPage />} />
        <Route path="/creator/payments/:id" element={<CreatorPaymentDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function page(content: CreatorPayment[], currentPage = 0, totalElements = content.length) {
  return {
    content,
    page: currentPage,
    size: 20,
    totalElements,
    totalPages: Math.ceil(totalElements / 20),
  }
}

it('lists stored amounts and states in one request without loading item details', async () => {
  api.mockResolvedValueOnce(
    page([
      { ...payment, campaignStatus: 'COMPLETED', escrow: released },
      {
        ...payment,
        campaignId: 43,
        name: 'First checkout',
        campaignStatus: 'AWAITING_PAYMENT',
        escrow: null,
      },
      {
        ...payment,
        campaignId: 44,
        name: 'Closed campaign',
        campaignStatus: 'CANCELLED',
        escrow: null,
      },
    ]),
  )
  openRoute('/creator/payments')

  const paid = await screen.findByRole('row', { name: /Summer campaign/ })
  expect(within(paid).getByText('Beirut Bakery')).toBeInTheDocument()
  expect(within(paid).getByText('$200.03')).toBeInTheDocument()
  expect(within(paid).getByText('Amount received $170.03')).toBeInTheDocument()
  expect(within(paid).getByText('Released')).toBeInTheDocument()
  expect(within(paid).getByRole('link', { name: 'View payment' })).toHaveAttribute(
    'href',
    '/creator/payments/42',
  )
  expect(
    within(screen.getByRole('row', { name: /First checkout/ })).getByText('Awaiting payment'),
  ).toBeInTheDocument()
  expect(
    within(screen.getByRole('row', { name: /Closed campaign/ })).getByText('No payment'),
  ).toBeInTheDocument()
  expect(api.mock.calls).toEqual([['/api/creator/payments?page=0']])
})

it('reports list errors and only requests the current page', async () => {
  api.mockRejectedValueOnce(new Error('Server error'))
  openRoute('/creator/payments')

  expect(await screen.findByRole('alert')).toHaveTextContent('Could not load your payments.')
  expect(screen.queryByText('No payments yet')).not.toBeInTheDocument()
  expect(api).toHaveBeenCalledTimes(1)
})

it('shows an empty payment list', async () => {
  api.mockResolvedValueOnce(page([]))
  openRoute('/creator/payments')

  expect(await screen.findByRole('heading', { name: 'No payments yet' })).toBeInTheDocument()
})

it('loads each page through the list endpoint and exposes forward and back controls', async () => {
  api.mockResolvedValueOnce(page([payment], 0, 21))
  api.mockResolvedValueOnce(
    page([{ ...payment, campaignId: 43, name: 'Earlier payment', escrow: null }], 1, 21),
  )
  openRoute('/creator/payments')

  expect(await screen.findByText('Page 1 of 2')).toBeInTheDocument()
  fireEvent.click(screen.getByRole('link', { name: 'Next' }))

  expect(await screen.findByText('Earlier payment')).toBeInTheDocument()
  expect(screen.getByText('Page 2 of 2')).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Previous' })).toHaveAttribute(
    'href',
    '/creator/payments?page=0',
  )
  expect(screen.queryByText('Summer campaign')).not.toBeInTheDocument()
  expect(api.mock.calls).toEqual([
    ['/api/creator/payments?page=0'],
    ['/api/creator/payments?page=1'],
  ])
})

it('ignores an old list response that completes after navigation', async () => {
  let finishFirstPage!: (value: CreatorPaymentPage) => void
  api.mockReturnValueOnce(
    new Promise((resolve) => {
      finishFirstPage = resolve
    }),
  )
  api.mockResolvedValueOnce(page([{ ...payment, name: 'Current page' }], 1, 21))
  openRoute('/creator/payments', true)
  fireEvent.click(screen.getByRole('link', { name: 'Jump to page two' }))

  expect(await screen.findByText('Current page')).toBeInTheDocument()
  await act(async () => finishFirstPage(page([payment], 0, 21)))
  expect(screen.getByText('Current page')).toBeInTheDocument()
  expect(screen.queryByText('Summer campaign')).not.toBeInTheDocument()
})

// TC-F25.1.1
it('shows released escrow and the stored fee and net payout', async () => {
  openPayment({ campaignStatus: 'COMPLETED', escrow: released })

  expect(await screen.findByText('Released')).toBeInTheDocument()
  expect(screen.getByText('Original escrow amount')).toBeInTheDocument()
  expect(screen.getByText('Amount received')).toBeInTheDocument()
  expect(screen.getByText('$170.03')).toBeInTheDocument()
  expect(screen.getByText('Flavors fee')).toBeInTheDocument()
  expect(screen.getByText('$30.00')).toBeInTheDocument()
  expect(api.mock.calls).toEqual([['/api/creator/payments/42']])
})

// TC-F25.1.2
it('shows an open dispute with Frozen escrow and no released amount', async () => {
  openPayment({ campaignStatus: 'DISPUTED', escrow: { ...held, status: 'FROZEN' } })

  expect(await screen.findByText('Frozen')).toBeInTheDocument()
  expect(screen.getByText('Dispute open')).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

// TC-F25.1.3
it('shows Awaiting payment and the agreed amount before the first checkout', async () => {
  openPayment({ campaignStatus: 'AWAITING_PAYMENT', escrow: null })

  expect(await screen.findByText('Awaiting payment')).toBeInTheDocument()
  expect(screen.getByText('Agreed amount')).toBeInTheDocument()
  expect(screen.getByText('$200.03')).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it.each(['CANCELLED', 'REJECTED', 'DECLINED', 'EXPIRED', 'REMOVED'] as const)(
  'shows No payment for %s without escrow',
  async (campaignStatus) => {
    openPayment({ campaignStatus, agreedPriceCents: null, escrow: null })

    expect(await screen.findByText('No payment')).toBeInTheDocument()
    expect(screen.queryByText('Awaiting payment')).not.toBeInTheDocument()
  },
)

it.each([
  ['PENDING', 'Payment pending'],
  ['FAILED', 'Payment failed'],
] as const)(
  'shows the actual %s charge state while payment is incomplete',
  async (chargeStatus, label) => {
    openPayment({
      campaignStatus: 'AWAITING_PAYMENT',
      escrow: { ...held, status: 'PENDING', heldAt: null, chargeStatus },
    })

    expect(await screen.findByText(label)).toBeInTheDocument()
    expect(screen.getByText('Expected payment')).toBeInTheDocument()
    expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
  },
)

it('shows held escrow with no payout before release authorization', async () => {
  openPayment()

  expect(await screen.findByText('Held')).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it('keeps a confirmed late brand charge visible on an expired campaign', async () => {
  openPayment({
    campaignStatus: 'EXPIRED',
    escrow: { ...held, status: 'PENDING', heldAt: null, chargeStatus: 'SUCCEEDED' },
  })

  expect(await screen.findByText('Payment received outside escrow')).toBeInTheDocument()
  expect(screen.getByText('Confirmed brand charge')).toBeInTheDocument()
  expect(screen.getByText('$200.03')).toBeInTheDocument()
  expect(screen.queryByText('Awaiting payment')).not.toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it('shows a decided dispute with an authorized refund and an expected net payout', async () => {
  openPayment({
    campaignStatus: 'DISPUTED',
    disputeDecided: true,
    escrow: {
      ...authorized,
      status: 'FROZEN',
      amountCents: 333,
      creatorGrossCents: 167,
      feeCents: 25,
      creatorNetCents: 142,
      authorizationSource: 'DISPUTE_DECISION',
      settlementStatus: 'PENDING',
      refundStatus: 'AUTHORIZED',
      refundAmountCents: 166,
    },
  })

  expect(await screen.findByText('Dispute decided, settlement pending')).toBeInTheDocument()
  expect(screen.getByText('Refund pending')).toBeInTheDocument()
  expect(screen.getByText('Authorized refund')).toBeInTheDocument()
  expect(screen.getByText('$1.66')).toBeInTheDocument()
  expect(screen.getByText('Expected net payout')).toBeInTheDocument()
  expect(screen.queryByText('Confirmed refund')).not.toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it.each(['CANCELLED', 'REMOVED'] as const)(
  'shows a pending refund for %s with held escrow',
  async (campaignStatus) => {
    openPayment({ campaignStatus, cancellationRefundRequested: campaignStatus === 'CANCELLED' })

    expect(await screen.findByText('Refund pending')).toBeInTheDocument()
    expect(screen.getByText('Held')).toBeInTheDocument()
    expect(screen.queryByText('Refunded')).not.toBeInTheDocument()
  },
)

it.each(['CANCELLED', 'REMOVED'] as const)(
  'shows a confirmed refund for %s without a payout',
  async (campaignStatus) => {
    openPayment({
      campaignStatus,
      cancellationRefundRequested: campaignStatus === 'CANCELLED',
      escrow: { ...held, status: 'REFUNDED', moneyOutcome: 'REFUNDED', refundedCents: 20003 },
    })

    expect(await screen.findByText('Refunded')).toBeInTheDocument()
    expect(screen.getByText('Confirmed refund')).toBeInTheDocument()
    expect(screen.queryByText('Refund pending')).not.toBeInTheDocument()
    expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
  },
)

it('shows a settled dispute with a full refund to the brand', async () => {
  openPayment({
    campaignStatus: 'COMPLETED',
    disputeDecided: true,
    escrow: {
      ...held,
      status: 'REFUNDED',
      moneyOutcome: 'REFUNDED',
      refundedCents: 20003,
      refundStatus: 'CONFIRMED',
      refundAmountCents: 20003,
      settlementStatus: 'SETTLED',
    },
  })

  expect(await screen.findByText('Refunded')).toBeInTheDocument()
  expect(screen.getByText('Dispute settled')).toBeInTheDocument()
  expect(screen.getByText('Confirmed refund')).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it('shows the recorded split refund, gross allocation, fee and net payout', async () => {
  const escrow: Escrow = {
    ...released,
    amountCents: 333,
    creatorGrossCents: 167,
    feeCents: 25,
    creatorNetCents: 142,
    refundedCents: 166,
    moneyOutcome: 'SPLIT',
    authorizationSource: 'DISPUTE_DECISION',
    refundStatus: 'CONFIRMED',
    refundAmountCents: 166,
    settlementStatus: 'SETTLED',
    simulated: true,
    collectionSimulated: true,
  }
  openPayment({ campaignStatus: 'COMPLETED', agreedPriceCents: 333, disputeDecided: true, escrow })

  expect(await screen.findByText('Split payment')).toBeInTheDocument()
  expect(screen.getByText('$3.33')).toBeInTheDocument()
  expect(screen.getByText('$1.66')).toBeInTheDocument()
  expect(screen.getByText('$1.67')).toBeInTheDocument()
  expect(screen.getByText('$0.25')).toBeInTheDocument()
  expect(screen.getByText('$1.42')).toBeInTheDocument()
  expect(screen.getByText('Simulated net payout')).toBeInTheDocument()
})

it.each([
  ['SUBMITTED', 'Submitted, awaiting confirmation'],
  ['FAILED', 'Failed'],
] as const)(
  'shows a %s payout separately from escrow and never calls it received',
  async (payoutStatus, label) => {
    openPayment({
      campaignStatus: 'PROOF_SUBMITTED',
      escrow: {
        ...authorized,
        payoutStatus,
        submittedAt: payoutStatus === 'SUBMITTED' ? timestamp : null,
      },
    })

    expect(await screen.findByText(label)).toBeInTheDocument()
    expect(screen.getByText('Held')).toBeInTheDocument()
    expect(screen.getByText('Expected net payout')).toBeInTheDocument()
    expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
  },
)

it('shows payout manual review independently of the current provider status', async () => {
  openPayment({
    campaignStatus: 'PROOF_SUBMITTED',
    escrow: {
      ...authorized,
      payoutStatus: 'UNKNOWN',
      payoutNeedsReview: true,
    },
  })

  expect(await screen.findByRole('alert')).toHaveTextContent('Payout requires manual review.')
  expect(screen.getByText('Awaiting provider reconciliation')).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it('shows a detail error when access is refused', async () => {
  api.mockRejectedValueOnce(new Error('Not found'))
  openRoute('/creator/payments/42')

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'Could not load this campaign payment.',
  )
  expect(screen.getByRole('link', { name: 'Back to payments' })).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
  expect(api.mock.calls).toEqual([['/api/creator/payments/42']])
})
