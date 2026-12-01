import { act, fireEvent, render, screen } from '@testing-library/react'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Campaign } from '../api/campaigns'
import { ApiError, apiFetch } from '../api/client'
import { CreatorCampaignDetailPage } from './CreatorCampaignDetailPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))

// A paid campaign also shows the delivery proof form (EEC-46), which CreatorProofSection.test.tsx covers; these tests
// are about answering the request and waiting for payment, so the proof section and its extra request are left out.
vi.mock('./CreatorProofSection', () => ({ CreatorProofSection: () => null }))

const apiFetchMock = vi.mocked(apiFetch)

const waiting: Campaign = {
  id: 42,
  name: 'Summer menu launch',
  status: 'AWAITING_CREATOR_RESPONSE',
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
  agreedPriceCents: null,
  paymentDeadline: null,
  acceptedAt: null,
  escrowStatus: null,
  reviewEligible: false,
  createdAt: '2030-01-01T09:00:00Z',
  updatedAt: '2030-01-01T10:00:00Z',
}

let intervals: Array<() => void> = []

beforeEach(() => {
  apiFetchMock.mockReset()
  intervals = []
  vi.spyOn(window, 'setInterval').mockImplementation(((handler: () => void, delay: number) => {
    if (delay === 30_000) intervals.push(handler)
    return 1
  }) as unknown as typeof window.setInterval)
})

afterEach(() => {
  vi.restoreAllMocks()
})

const awaitingPayment: Campaign = {
  ...waiting,
  status: 'AWAITING_PAYMENT',
  agreedPriceCents: 65000,
  paymentDeadline: '2099-01-05T10:00:00Z',
  acceptedAt: '2099-01-02T10:00:00Z',
}

const reconfirming: Campaign = {
  ...waiting,
  status: 'AWAITING_CREATOR_RECONFIRMATION',
  agreedPriceCents: 65000,
  reconfirmationDeadline: '2099-01-02T10:00:00Z',
  deliverables: [{ platform: 'INSTAGRAM', type: 'STORY', count: 3 }],
}

function openCampaign() {
  render(
    <MemoryRouter initialEntries={['/creator/campaigns/42']}>
      <Link to="/creator/campaigns/43">Other campaign</Link>
      <Routes>
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

it('refreshes a countered campaign, displays the approved terms and starts payment on confirmation', async () => {
  let current: Campaign = {
    ...waiting,
    status: 'COUNTERED',
    brandResponseDeadline: '2099-01-01T10:00:00Z',
  }
  apiFetchMock.mockImplementation(async (path, init) => {
    if (path.endsWith('/counter-offer/confirm') && init?.method === 'POST') {
      current = { ...awaitingPayment, deliverables: reconfirming.deliverables }
      return undefined
    }
    return current
  })
  openCampaign()
  expect(await screen.findByText(/Brand response due/)).toBeInTheDocument()
  current = reconfirming
  await act(async () => intervals[0]())
  expect(await screen.findByText(/Re-confirm by/)).toBeInTheDocument()
  expect(screen.getByText('$650.00')).toBeInTheDocument()
  expect(screen.getByText('3 × Instagram story')).toBeInTheDocument()
  expect(screen.queryByText('Payment deadline')).not.toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Confirm approved terms' }))
  expect(await screen.findByText('Approved terms confirmed.')).toBeInTheDocument()
  expect(await screen.findByText('Payment deadline')).toBeInTheDocument()
  expect(screen.getByText('3 × Instagram story')).toBeInTheDocument()
})

it('reports a refused confirmation request and lets the creator decline the terms', async () => {
  apiFetchMock.mockImplementation(async (path) => {
    if (path.endsWith('/confirm')) throw new ApiError(409, { detail: 'Account disconnected' })
    if (path.endsWith('/refuse')) return undefined
    return reconfirming
  })
  openCampaign()
  fireEvent.click(await screen.findByRole('button', { name: 'Confirm approved terms' }))
  expect(await screen.findByText('Account disconnected')).toBeInTheDocument()
  fireEvent.click(screen.getByRole('button', { name: 'Decline approved terms' }))
  expect(await screen.findByText('Approved terms declined.')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Confirm approved terms' })).not.toBeInTheDocument()
})

it('disables both actions while confirming and ignores a late response after navigation', async () => {
  let finish!: () => void
  const response = new Promise<void>((resolve) => {
    finish = resolve
  })
  apiFetchMock.mockImplementation(async (path) => {
    if (path.endsWith('/confirm')) return response
    if (path.endsWith('/43')) return { ...waiting, id: 43, name: 'Other campaign detail' }
    return reconfirming
  })
  openCampaign()
  const confirm = await screen.findByRole('button', { name: 'Confirm approved terms' })
  fireEvent.click(confirm)
  expect(confirm).toBeDisabled()
  expect(screen.getByRole('button', { name: 'Decline approved terms' })).toBeDisabled()
  fireEvent.click(confirm)
  expect(apiFetchMock.mock.calls.filter(([path]) => path.endsWith('/confirm'))).toHaveLength(1)
  fireEvent.click(screen.getByRole('link', { name: 'Other campaign' }))
  expect(await screen.findByRole('heading', { name: 'Other campaign detail' })).toBeInTheDocument()
  await act(async () => finish())
  expect(screen.queryByText('Approved terms confirmed.')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Accept campaign' })).toBeInTheDocument()
})

it('ignores a negotiation refresh that finishes after opening another campaign', async () => {
  let finish!: (campaign: Campaign) => void
  const response = new Promise<Campaign>((resolve) => {
    finish = resolve
  })
  apiFetchMock.mockResolvedValueOnce({
    ...waiting,
    status: 'COUNTERED',
    brandResponseDeadline: '2099-01-01T10:00:00Z',
  })
  apiFetchMock.mockImplementation(async (path) => {
    if (path.endsWith('/43')) return { ...waiting, id: 43, name: 'Other campaign detail' }
    return response
  })
  openCampaign()
  expect(await screen.findByText('Counter-offer under review')).toBeInTheDocument()
  act(() => intervals[0]())
  fireEvent.click(screen.getByRole('link', { name: 'Other campaign' }))
  expect(await screen.findByRole('heading', { name: 'Other campaign detail' })).toBeInTheDocument()
  await act(async () => finish(reconfirming))
  expect(screen.queryByRole('button', { name: 'Confirm approved terms' })).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Accept campaign' })).toBeEnabled()
})

it('closes confirmation actions while the server still shows the expired phase', async () => {
  apiFetchMock.mockResolvedValue({
    ...reconfirming,
    reconfirmationDeadline: '2000-01-01T00:00:00Z',
  })
  openCampaign()
  expect(await screen.findByText('The re-confirmation deadline has passed.')).toBeInTheDocument()
  const confirm = screen.getByRole('button', { name: 'Confirm approved terms' })
  expect(confirm).toBeDisabled()
  expect(screen.getByRole('button', { name: 'Decline approved terms' })).toBeDisabled()
  fireEvent.click(confirm)
  expect(apiFetchMock.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false)
})

it('shows the payment deadline right after the creator accepts in the same session', async () => {
  apiFetchMock
    .mockResolvedValueOnce(waiting)
    .mockResolvedValueOnce(undefined)
    .mockResolvedValue(awaitingPayment)

  render(
    <MemoryRouter initialEntries={['/creator/campaigns/42']}>
      <Routes>
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  fireEvent.click(await screen.findByRole('button', { name: 'Accept campaign' }))

  expect(await screen.findByText(/left to pay/)).toBeInTheDocument()
})

it('keeps checking the brand payment after the creator accepts in the same session', async () => {
  apiFetchMock
    .mockResolvedValueOnce(waiting)
    .mockResolvedValueOnce(undefined)
    .mockResolvedValueOnce(awaitingPayment)
    .mockResolvedValue({ ...waiting, status: 'ACTIVE', escrowStatus: 'HELD' })

  render(
    <MemoryRouter initialEntries={['/creator/campaigns/42']}>
      <Routes>
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  fireEvent.click(await screen.findByRole('button', { name: 'Accept campaign' }))
  expect(await screen.findByText('Campaign accepted successfully.')).toBeInTheDocument()

  expect(intervals).toHaveLength(1)
  act(() => intervals[0]())

  expect(await screen.findByText('Held')).toBeInTheDocument()
})
