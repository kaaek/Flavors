import { render, screen } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { getCreatorCampaign } from '../api/campaigns'
import { getEscrow, type Escrow } from '../api/payments'
import { CreatorPaymentDetailPage } from './CreatorPaymentsPage'

vi.mock('../api/campaigns', async (original) => ({
  ...(await original<typeof import('../api/campaigns')>()),
  getCreatorCampaign: vi.fn(),
}))

vi.mock('../api/payments', async (original) => ({
  ...(await original<typeof import('../api/payments')>()),
  getEscrow: vi.fn(),
}))

const loadCampaign = vi.mocked(getCreatorCampaign)
const loadEscrow = vi.mocked(getEscrow)

const campaign = {
  id: 42,
  name: 'Summer campaign',
  status: 'COMPLETED',
  creator: { id: 2, displayName: 'Lara' },
  branches: [],
  priceOfferedCents: 20000,
  agreedPriceCents: 20000,
  startDate: null,
  lastPostingDate: null,
  deliverables: [],
  contentRequirements: null,
  screenshotsRequired: false,
  sentAt: null,
  responseDeadline: null,
  paymentDeadline: null,
  acceptedAt: null,
  escrowStatus: 'RELEASED',
  createdAt: '2026-11-17T12:00:00Z',
  updatedAt: '2026-11-17T12:00:00Z',
} as const

const escrow: Escrow = {
  campaignId: 42,
  status: 'RELEASED',
  amountCents: 20000,
  heldAt: null,
  releasedAt: '2026-11-17T12:00:00Z',
  updatedAt: '2026-11-17T12:00:00Z',
  feeCents: 3000,
  creatorNetCents: 17000,
  payoutStatus: 'CONFIRMED',
  authorizationSource: 'APPROVAL',
  authorizedAt: null,
  submittedAt: null,
  confirmedAt: null,
  simulated: false,
  payoutAvailable: true,
  payoutNeedsReview: false,
}

beforeEach(() => {
  vi.resetAllMocks()
})

function openPayment() {
  render(
    <MemoryRouter initialEntries={['/creator/payments/42']}>
      <Routes>
        <Route path="/creator/payments/:id" element={<CreatorPaymentDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

function mockCampaign(status: 'RELEASED' | 'FROZEN' | 'REFUNDED' | 'PENDING' | null) {
  loadCampaign.mockResolvedValue({
    ...campaign,
    branches: [],
    deliverables: [],
    escrowStatus: status,
  })
}

// TC-F25.1.1
it('shows released escrow and the net amount after the fee', async () => {
  mockCampaign('RELEASED')
  loadEscrow.mockResolvedValue(escrow)

  openPayment()

  expect(await screen.findByText('Released')).toBeInTheDocument()
  expect(screen.getByText('Amount received')).toBeInTheDocument()
  expect(screen.getByText('$170.00')).toBeInTheDocument()
  expect(screen.getByText('$30.00')).toBeInTheDocument()

  expect(loadEscrow).toHaveBeenCalledWith('creator', 42)
})

// TC-F25.1.2
it('shows Frozen without a released amount', async () => {
  mockCampaign('FROZEN')

  loadEscrow.mockResolvedValue({
    ...escrow,
    status: 'FROZEN',
    payoutStatus: null,
  })

  openPayment()

  expect(await screen.findByText('Frozen')).toBeInTheDocument()
  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

// TC-F25.1.3
it('shows Awaiting payment when no payment exists', async () => {
  mockCampaign(null)

  openPayment()

  expect(await screen.findByText('Awaiting payment')).toBeInTheDocument()

  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()

  expect(loadEscrow).not.toHaveBeenCalled()
})

it('shows Awaiting payment for pending escrow', async () => {
  mockCampaign('PENDING')

  loadEscrow.mockResolvedValue({
    ...escrow,
    status: 'PENDING',
    payoutStatus: null,
  })

  openPayment()

  expect(await screen.findByText('Awaiting payment')).toBeInTheDocument()

  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it('shows Refunded without a released amount', async () => {
  mockCampaign('REFUNDED')

  loadEscrow.mockResolvedValue({
    ...escrow,
    status: 'REFUNDED',
    payoutStatus: null,
  })

  openPayment()

  expect(await screen.findByText('Refunded')).toBeInTheDocument()

  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})

it('does not load escrow when campaign access is refused', async () => {
  loadCampaign.mockRejectedValue(new Error('Not found'))

  openPayment()

  expect(await screen.findByRole('alert')).toHaveTextContent(
    'Could not load this campaign payment.',
  )

  expect(loadEscrow).not.toHaveBeenCalled()

  expect(screen.queryByText('Amount received')).not.toBeInTheDocument()
})
