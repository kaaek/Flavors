import { render, screen } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import type { Campaign } from '../api/campaigns'
import { apiFetch } from '../api/client'
import { CampaignDetailPage } from './CampaignDetailPage'

vi.mock('./CampaignReviewForm', () => ({
  CampaignReviewForm: ({ campaignId }: { campaignId: number }) => (
    <div data-testid="campaign-review-form">{campaignId}</div>
  ),
}))

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const campaign: Campaign = {
  id: 42,
  name: 'Summer menu launch',
  status: 'AWAITING_PAYMENT',
  creator: { id: 3, displayName: 'Nour Haddad' },
  branches: [{ id: 11, name: 'Hamra', location: 'Beirut' }],
  priceOfferedCents: 50000,
  startDate: '2030-01-10',
  lastPostingDate: '2030-01-30',
  deliverables: [{ platform: 'INSTAGRAM', type: 'REEL', count: 2 }],
  contentRequirements: null,
  screenshotsRequired: false,
  sentAt: '2030-01-01T10:00:00Z',
  responseDeadline: '2030-01-04T10:00:00Z',
  agreedPriceCents: 65000,
  paymentDeadline: '2030-01-05T10:00:00Z',
  acceptedAt: '2030-01-02T10:00:00Z',
  escrowStatus: null,
  reviewEligible: false,
  createdAt: '2030-01-01T09:00:00Z',
  updatedAt: '2030-01-02T10:00:00Z',
}

function renderPage() {
  render(
    <MemoryRouter initialEntries={['/brand/campaigns/42']}>
      <Routes>
        <Route path="/brand/campaigns/:id" element={<CampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

beforeEach(() => {
  apiFetchMock.mockReset()
})

it('shows the agreed price, the payment deadline and when it was accepted next to the original price', async () => {
  apiFetchMock.mockResolvedValue(campaign)
  renderPage()

  expect(await screen.findByText('Agreed price')).toBeInTheDocument()
  expect(screen.getByText('$650.00')).toBeInTheDocument()
  expect(screen.getByText('$500.00')).toBeInTheDocument()
  expect(screen.getByText('Pay by')).toBeInTheDocument()
  expect(screen.getByText('Accepted')).toBeInTheDocument()
})

it('does not show agreed price, payment deadline or accepted rows before the creator accepts', async () => {
  apiFetchMock.mockResolvedValue({
    ...campaign,
    status: 'AWAITING_CREATOR_RESPONSE',
    agreedPriceCents: null,
    paymentDeadline: null,
    acceptedAt: null,
  })
  renderPage()

  expect(await screen.findByText('Price offered')).toBeInTheDocument()
  expect(screen.queryByText('Agreed price')).not.toBeInTheDocument()
  expect(screen.queryByText('Pay by')).not.toBeInTheDocument()
  expect(screen.queryByText('Accepted')).not.toBeInTheDocument()
})

it('does not offer reviews for active campaigns', async () => {
  apiFetchMock.mockResolvedValue({
    ...campaign,
    status: 'ACTIVE',
  })

  renderPage()

  expect(await screen.findByText('Summer menu launch')).toBeInTheDocument()
  expect(screen.queryByTestId('campaign-review-form')).not.toBeInTheDocument()
})

it('offers reviews for completed campaigns', async () => {
  apiFetchMock.mockResolvedValue({
    ...campaign,
    status: 'COMPLETED',
    reviewEligible: true,
  })

  renderPage()

  expect(await screen.findByTestId('campaign-review-form')).toHaveTextContent('42')
})
vi.mock('./BrandProofSection', () => ({
  BrandProofSection: () => <div data-testid="brand-proof-section" />,
}))

// TC-F1.4.4
it('does not offer reviews while a dispute is open', async () => {
  apiFetchMock.mockResolvedValue({
    ...campaign,
    status: 'DISPUTED',
    escrowStatus: 'FROZEN',
    reviewEligible: false,
  })

  renderPage()

  expect(await screen.findByText('Summer menu launch')).toBeInTheDocument()
  expect(screen.queryByTestId('campaign-review-form')).not.toBeInTheDocument()
})

// TC-F1.4.5
it.each(['CANCELLED', 'REMOVED'] as const)(
  'offers reviews for a refunded %s campaign',
  async (status) => {
    apiFetchMock.mockResolvedValue({
      ...campaign,
      status,
      escrowStatus: 'REFUNDED',
      reviewEligible: true,
    })

    renderPage()

    expect(await screen.findByTestId('campaign-review-form')).toHaveTextContent('42')
  },
)

// TC-F1.4.6
it.each(['RELEASED', 'REFUNDED'] as const)(
  'offers reviews after a dispute is settled with escrow %s',
  async (escrowStatus) => {
    apiFetchMock.mockResolvedValue({
      ...campaign,
      status: 'COMPLETED',
      escrowStatus,
      reviewEligible: true,
    })

    renderPage()

    expect(await screen.findByTestId('campaign-review-form')).toHaveTextContent('42')
  },
)

it.each(['CANCELLED', 'REMOVED'] as const)(
  'does not offer reviews for a %s campaign with a pending refund',
  async (status) => {
    apiFetchMock.mockResolvedValue({
      ...campaign,
      status,
      escrowStatus: 'HELD',
      reviewEligible: false,
    })

    renderPage()

    expect(await screen.findByText('Summer menu launch')).toBeInTheDocument()
    expect(screen.queryByTestId('campaign-review-form')).not.toBeInTheDocument()
  },
)

it('does not offer reviews for an unpaid cancellation', async () => {
  apiFetchMock.mockResolvedValue({
    ...campaign,
    status: 'CANCELLED',
    escrowStatus: null,
    reviewEligible: false,
  })

  renderPage()

  expect(await screen.findByText('Summer menu launch')).toBeInTheDocument()
  expect(screen.queryByTestId('campaign-review-form')).not.toBeInTheDocument()
})

it('does not offer reviews while dispute settlement is pending', async () => {
  apiFetchMock.mockResolvedValue({
    ...campaign,
    status: 'DISPUTED',
    escrowStatus: 'FROZEN',
    reviewEligible: false,
  })

  renderPage()

  expect(await screen.findByText('Summer menu launch')).toBeInTheDocument()
  expect(screen.queryByTestId('campaign-review-form')).not.toBeInTheDocument()
})
