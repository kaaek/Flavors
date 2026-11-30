import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import { AdminPaymentMonitoringPage } from './AdminPaymentMonitoringPage'

vi.mock('../api/client', () => ({ apiFetch: vi.fn() }))
const request = vi.mocked(apiFetch)

const awaiting = {
  campaignId: 9,
  campaignName: 'Awaiting campaign',
  brandName: 'Burger Co',
  creatorName: 'Lara',
  campaignStatus: 'AWAITING_PAYMENT',
  moneyOutcome: null,
  disputeStatus: null,
  cancellationOutcome: null,
  expectedAmountCents: 20_000,
  escrow: null,
  paymentStatus: 'AWAITING_PAYMENT',
  awaitingPayment: true,
  refundPending: false,
  settlementPending: false,
}

const split = {
  ...awaiting,
  campaignId: 8,
  campaignName: 'Split campaign',
  campaignStatus: 'COMPLETED',
  moneyOutcome: 'SPLIT',
  disputeStatus: 'DECIDED',
  paymentStatus: 'SPLIT',
  awaitingPayment: false,
  expectedAmountCents: 19_000,
  escrow: {
    escrowStatus: 'RELEASED',
    amountCents: 20_000,
    latestChargeStatus: 'SUCCEEDED',
    payoutStatus: 'CONFIRMED',
    payoutRetryable: false,
    payoutAmountCents: 10_200,
    paidOutCents: 10_200,
    refundedCents: 8_000,
    needsReview: false,
    refunds: {
      authorizedCount: 0,
      confirmedCount: 1,
      authorizedCents: 0,
      confirmedCents: 8_000,
      retryPending: false,
      needsAttention: false,
      attempts: null,
      lastErrorCode: null,
      authorizedAt: null,
    },
    settlement: {
      creatorSharePercent: 60,
      creatorNetCents: 10_200,
      refundCents: 8_000,
      settledAt: '2026-01-01T12:00:00Z',
    },
  },
}

function page<T>(content: T[], page = 0, totalElements = content.length) {
  return { content, page, totalElements, size: 1, totalPages: totalElements }
}

function transaction(id: number, type: string, status: string) {
  return { id, type, status, amountCents: 8_000, createdAt: '2026-01-01T12:00:00Z' }
}

describe('admin payment monitoring', () => {
  beforeEach(() => request.mockReset())
  afterEach(() => vi.useRealTimers())

  it('shows actual and expected amounts, readable split and operation labels, and paged history', async () => {
    const heldEscrow = {
      ...split.escrow,
      escrowStatus: 'HELD',
      payoutStatus: null,
      payoutAmountCents: null,
      paidOutCents: 0,
      refundedCents: 0,
      refunds: {
        authorizedCount: 0,
        confirmedCount: 0,
        authorizedCents: 0,
        confirmedCents: 0,
        retryPending: false,
        needsAttention: false,
        attempts: null,
        lastErrorCode: null,
        authorizedAt: null,
      },
      settlement: null,
    }
    const cancelled = {
      ...awaiting,
      campaignId: 7,
      campaignName: 'Cancelled campaign',
      campaignStatus: 'CANCELLED',
      cancellationOutcome: 'FULL_REFUND',
      paymentStatus: 'REFUND_PENDING',
      awaitingPayment: false,
      refundPending: true,
      escrow: heldEscrow,
    }
    const pendingReview = {
      ...awaiting,
      campaignId: 6,
      campaignName: 'Payout under review',
      campaignStatus: 'PROOF_SUBMITTED',
      paymentStatus: 'PAYOUT_UNKNOWN',
      awaitingPayment: false,
      escrow: {
        ...heldEscrow,
        payoutStatus: 'UNKNOWN',
        payoutAmountCents: 17_000,
        needsReview: true,
      },
    }
    request
      .mockResolvedValueOnce({
        ...page([awaiting, split, cancelled, pendingReview]),
        size: 20,
        totalPages: 1,
      })
      .mockResolvedValueOnce({
        payment: split,
        history: page([transaction(4, 'REFUND', 'SUCCEEDED')], 0, 2),
      })
      .mockResolvedValueOnce({
        payment: split,
        history: page([transaction(3, 'RELEASE', 'FAILED')], 1, 2),
      })
    render(<AdminPaymentMonitoringPage />)

    expect(screen.getByRole('status')).toHaveTextContent('Loading payments')
    expect(await screen.findByText('$200.00 expected')).toBeInTheDocument()
    const payments = screen.getByRole('table', { name: 'Campaign payments' })
    const campaignNames = within(payments)
      .getAllByRole('row')
      .slice(1)
      .map((row) => within(row).getAllByRole('cell')[0].textContent)
    expect(campaignNames).toEqual([
      'Awaiting campaign',
      'Split campaign',
      'Cancelled campaign',
      'Payout under review',
    ])
    const splitRow = screen.getByRole('row', { name: /Split campaign/ })
    expect(within(splitRow).getByText('$200.00 recorded escrow')).toBeInTheDocument()
    expect(within(splitRow).getByText('Split settlement complete')).toBeInTheDocument()
    const reviewRow = screen.getByRole('row', { name: /Payout under review/ })
    expect(within(reviewRow).getByText('Needs manual review')).toBeInTheDocument()
    const cancelledRow = screen.getByRole('row', { name: /Cancelled campaign/ })
    expect(within(cancelledRow).getByText('Refund pending')).toBeInTheDocument()

    fireEvent.click(within(splitRow).getByRole('button', { name: /view payment/i }))
    const details = screen.getByRole('region', { name: 'Payment details' })
    expect(await within(details).findByText('Split settlement')).toBeInTheDocument()
    expect(within(details).getByText('Decided')).toBeInTheDocument()
    expect(within(details).getByText('Complete')).toBeInTheDocument()
    expect(within(details).getByText('$102.00')).toBeInTheDocument()
    expect(within(details).getByText('Confirmed refunds')).toBeInTheDocument()
    expect(within(details).getByRole('row', { name: /Refund Succeeded/ })).toBeInTheDocument()

    fireEvent.click(within(details).getByRole('button', { name: 'Next' }))
    expect(
      await within(details).findByRole('row', { name: /Creator payout Failed/ }),
    ).toBeInTheDocument()
    expect(request).toHaveBeenLastCalledWith('/api/admin/payments/8?page=1')
    expect(within(details).getByRole('button', { name: 'Next' })).toBeDisabled()
  })

  it('flags a stuck refund with its attempts, last error and authorization time', async () => {
    const stuck = {
      ...awaiting,
      campaignId: 9,
      campaignName: 'Stuck refund campaign',
      campaignStatus: 'CANCELLED',
      cancellationOutcome: 'FULL_REFUND',
      paymentStatus: 'REFUND_PENDING',
      awaitingPayment: false,
      refundPending: true,
      escrow: {
        ...split.escrow,
        escrowStatus: 'HELD',
        payoutStatus: null,
        payoutAmountCents: null,
        paidOutCents: 0,
        refundedCents: 0,
        refunds: {
          authorizedCount: 1,
          confirmedCount: 0,
          authorizedCents: 20_000,
          confirmedCents: 0,
          retryPending: true,
          needsAttention: true,
          attempts: 10,
          lastErrorCode: 'PROVIDER_REFUND_FAILED',
          authorizedAt: '2026-01-01T12:00:00Z',
        },
        settlement: null,
      },
    }
    request
      .mockResolvedValueOnce({ ...page([stuck]), size: 20, totalPages: 1 })
      .mockResolvedValueOnce({ payment: stuck, history: page([]) })
    render(<AdminPaymentMonitoringPage />)

    const row = await screen.findByRole('row', { name: /Stuck refund campaign/ })
    fireEvent.click(within(row).getByRole('button', { name: /view payment/i }))
    const details = screen.getByRole('region', { name: 'Payment details' })
    expect(await within(details).findByText('Stuck refund')).toBeInTheDocument()
    expect(within(details).getByText(/Needs attention · 10 failed attempts/)).toHaveTextContent(
      'Last error PROVIDER_REFUND_FAILED',
    )
  })

  it('pages through results and resets the page when the server filter changes', async () => {
    request
      .mockResolvedValueOnce(page([awaiting], 0, 2))
      .mockResolvedValueOnce(page([split], 1, 2))
      .mockResolvedValueOnce(page([]))
    render(<AdminPaymentMonitoringPage />)

    expect(await screen.findByText('Awaiting campaign')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Previous' })).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Next' }))
    expect(await screen.findByText('Split campaign')).toBeInTheDocument()
    expect(screen.queryByText('Awaiting campaign')).toBeNull()
    expect(screen.getByRole('button', { name: 'Next' })).toBeDisabled()
    expect(request).toHaveBeenLastCalledWith('/api/admin/payments?page=1')

    fireEvent.change(screen.getByRole('combobox', { name: 'Filter by status' }), {
      target: { value: 'FROZEN' },
    })
    expect(await screen.findByText('No campaign payments found on this page.')).toBeInTheDocument()
    expect(request).toHaveBeenLastCalledWith('/api/admin/payments?page=0&status=FROZEN')
  })

  it('shows a failed attempt alongside awaiting payment only while the campaign is still payable', async () => {
    request.mockResolvedValueOnce({
      ...page([
        { ...awaiting, paymentStatus: 'CHARGE_FAILED', campaignName: 'Failed attempt' },
        {
          ...awaiting,
          campaignId: 6,
          campaignName: 'Late charge',
          paymentStatus: 'CHARGE_RECEIVED',
          awaitingPayment: false,
        },
      ]),
      size: 20,
      totalPages: 1,
    })
    render(<AdminPaymentMonitoringPage />)

    const failed = await screen.findByRole('row', { name: /Failed attempt/ })
    expect(within(failed).getByText('Awaiting payment')).toBeInTheDocument()
    expect(within(failed).getByText('Charge failed')).toBeInTheDocument()
    const received = screen.getByRole('row', { name: /Late charge/ })
    expect(within(received).getByText('Charge received outside escrow')).toBeInTheDocument()
    expect(within(received).queryByText('Awaiting payment')).toBeNull()
  })

  it('refreshes the current filtered page and detail at 30 seconds without appending duplicate rows', async () => {
    vi.useFakeTimers()
    request
      .mockResolvedValueOnce(page([]))
      .mockResolvedValueOnce(
        page([{ ...split, campaignId: 10, campaignName: 'Other split campaign' }], 0, 2),
      )
      .mockResolvedValueOnce(page([split], 1, 2))
      .mockResolvedValueOnce({ payment: split, history: page([]) })
      .mockResolvedValueOnce(page([{ ...split, campaignName: 'Updated split campaign' }], 1, 2))
      .mockResolvedValueOnce({
        payment: split,
        history: page([transaction(4, 'REFUND', 'SUCCEEDED')]),
      })
    render(<AdminPaymentMonitoringPage />)
    await act(async () => {})
    await act(async () => {
      fireEvent.change(screen.getByRole('combobox'), { target: { value: 'SPLIT' } })
    })
    await act(async () => fireEvent.click(screen.getByRole('button', { name: 'Next' })))
    await act(async () => fireEvent.click(screen.getByRole('button', { name: /View payment/ })))

    await act(async () => vi.advanceTimersByTimeAsync(29_999))
    expect(request).toHaveBeenCalledTimes(4)
    await act(async () => vi.advanceTimersByTimeAsync(1))
    expect(request.mock.calls.slice(4)).toEqual([
      ['/api/admin/payments?page=1&status=SPLIT'],
      ['/api/admin/payments/8?page=0'],
    ])
    const list = screen.getByRole('table', { name: 'Campaign payments' })
    expect(within(list).getAllByRole('row')).toHaveLength(2)
    expect(within(list).getByText('Updated split campaign')).toBeInTheDocument()
    expect(screen.getByRole('combobox')).toHaveValue('SPLIT')
    expect(screen.getByRole('row', { name: /Refund Succeeded/ })).toBeInTheDocument()
  })

  it('ignores an older response after a filter change and shows a recoverable loading error', async () => {
    let completeOlder!: (result: unknown) => void
    request
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            completeOlder = resolve
          }),
      )
      .mockResolvedValueOnce(page([split]))
      .mockRejectedValueOnce(new Error('Service unavailable'))
      .mockResolvedValueOnce(page([awaiting]))
    render(<AdminPaymentMonitoringPage />)

    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'SPLIT' } })
    expect(await screen.findByText('Split campaign')).toBeInTheDocument()
    await act(async () => completeOlder(page([awaiting])))
    expect(screen.queryByText('Awaiting campaign')).toBeNull()

    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'FROZEN' } })
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not load campaign payments')
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'AWAITING_PAYMENT' } })
    await waitFor(() => expect(screen.getByText('Awaiting campaign')).toBeInTheDocument())
    expect(screen.queryByRole('alert')).toBeNull()
  })
})
