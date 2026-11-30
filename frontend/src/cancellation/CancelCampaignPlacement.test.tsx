import { render, screen } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import type { Campaign } from '../api/campaigns'
import type { CancellationOptions } from '../api/cancellation'
import { apiFetch } from '../api/client'
import { CampaignDetailPage } from '../brand/CampaignDetailPage'
import { CreatorCampaignDetailPage } from '../creator/CreatorCampaignDetailPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
vi.mock('../brand/BrandProofSection', () => ({ BrandProofSection: () => null }))
vi.mock('../creator/CreatorProofSection', () => ({ CreatorProofSection: () => null }))

const apiFetchMock = vi.mocked(apiFetch)

const campaign: Campaign = {
  id: 42,
  name: 'Summer menu launch',
  status: 'ACTIVE',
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

const options: CancellationOptions = {
  canCancel: true,
  stage: 'BEFORE_WORK',
  outcome: 'FULL_REFUND',
  warnsCanceller: true,
  blockedReason: null,
  canExtendPosting: false,
  postingExtensionUsed: false,
  lastPostingDate: '2030-01-30',
  cancellation: null,
}

/** The page's own campaign read, and the cancel panel's read, told apart by path. */
function serve(status: Campaign['status'], cancellation: CancellationOptions = options) {
  apiFetchMock.mockImplementation(((path: string) =>
    Promise.resolve(
      path.endsWith('/cancellation') ? cancellation : { ...campaign, status },
    )) as never)
}

beforeEach(() => {
  apiFetchMock.mockReset()
})

it('puts the cancel action on the brand campaign page of a paid campaign', async () => {
  serve('ACTIVE')
  render(
    <MemoryRouter initialEntries={['/brand/campaigns/42']}>
      <Routes>
        <Route path="/brand/campaigns/:id" element={<CampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  expect(await screen.findByRole('button', { name: 'Cancel campaign' })).toBeInTheDocument()
  expect(screen.getByText(/your payment is refunded in full/)).toBeInTheDocument()
  expect(apiFetchMock).toHaveBeenCalledWith('/api/brand/campaigns/42/cancellation')
})

it('puts the cancel action on the creator campaign page too', async () => {
  serve('ACTIVE')
  render(
    <MemoryRouter initialEntries={['/creator/campaigns/42']}>
      <Routes>
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  expect(await screen.findByRole('button', { name: 'Cancel campaign' })).toBeInTheDocument()
  expect(screen.getByText(/the brand is refunded in full/)).toBeInTheDocument()
  expect(apiFetchMock).toHaveBeenCalledWith('/api/creator/campaigns/42/cancellation')
})

it('shows how a cancelled campaign ended on both pages instead of a button', async () => {
  const cancelled: CancellationOptions = {
    ...options,
    canCancel: false,
    stage: null,
    outcome: null,
    cancellation: {
      cancelledBy: 'CREATOR',
      stage: 'BEFORE_WORK',
      outcome: 'FULL_REFUND',
      cancelledAt: '2030-01-03T10:00:00Z',
      refunded: true,
    },
  }
  serve('CANCELLED', cancelled)
  render(
    <MemoryRouter initialEntries={['/brand/campaigns/42']}>
      <Routes>
        <Route path="/brand/campaigns/:id" element={<CampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  expect(await screen.findByText(/The creator cancelled this campaign/)).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Cancel campaign' })).not.toBeInTheDocument()
})

it('does not show the cancel panel for a completed campaign', async () => {
  serve('COMPLETED')
  render(
    <MemoryRouter initialEntries={['/brand/campaigns/42']}>
      <Routes>
        <Route path="/brand/campaigns/:id" element={<CampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  await screen.findByText('Summer menu launch')
  expect(screen.queryByLabelText('Cancel campaign')).not.toBeInTheDocument()
  expect(apiFetchMock).not.toHaveBeenCalledWith('/api/brand/campaigns/42/cancellation')
})
