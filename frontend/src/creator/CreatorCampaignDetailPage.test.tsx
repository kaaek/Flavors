import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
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
const SUGGESTION = '/api/creator/campaigns/42/offer/suggestion'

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
  const setInterval = window.setInterval.bind(window)
  vi.spyOn(window, 'setInterval').mockImplementation(((handler: () => void, delay: number) => {
    if (delay !== 30_000) return setInterval(handler, delay)
    intervals.push(handler)
    return -intervals.length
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
  return render(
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
  await waitFor(() => expect(intervals[0]).toBeTypeOf('function'))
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
  await waitFor(() => expect(intervals[0]).toBeTypeOf('function'))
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
  let current = waiting
  apiFetchMock.mockImplementation(async (path) => {
    if (path === SUGGESTION) throw new Error('Suggestion unavailable')
    if (path.endsWith('/accept')) {
      current = awaitingPayment
      return undefined
    }
    return current
  })

  render(
    <MemoryRouter initialEntries={['/creator/campaigns/42']}>
      <Routes>
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  fireEvent.click(await screen.findByRole('button', { name: 'Accept campaign' }))

  expect(await screen.findByText(/left to pay/)).toBeInTheDocument()
  expect(await screen.findByText('Could not load the offer suggestion.')).toBeInTheDocument()
})

it('keeps checking the brand payment after the creator accepts in the same session', async () => {
  let current = waiting
  apiFetchMock.mockImplementation(async (path) => {
    if (path === SUGGESTION) return undefined
    if (path.endsWith('/accept')) {
      current = awaitingPayment
      return undefined
    }
    return current
  })

  render(
    <MemoryRouter initialEntries={['/creator/campaigns/42']}>
      <Routes>
        <Route path="/creator/campaigns/:id" element={<CreatorCampaignDetailPage />} />
      </Routes>
    </MemoryRouter>,
  )

  fireEvent.click(await screen.findByRole('button', { name: 'Accept campaign' }))
  expect(await screen.findByText('Campaign accepted successfully.')).toBeInTheDocument()

  await waitFor(() => expect(intervals).toHaveLength(1))
  current = { ...waiting, status: 'ACTIVE', escrowStatus: 'HELD' }
  act(() => intervals[0]())

  expect(await screen.findByText('Held')).toBeInTheDocument()
})

it('submits a trimmed suggestion and can update it after reloading the campaign', async () => {
  let saved: { text: string } | undefined
  apiFetchMock.mockImplementation(async (path, init) => {
    if (path !== SUGGESTION) return waiting
    if (init?.method === 'PUT') saved = init.body as { text: string }
    return saved
  })

  const page = openCampaign()
  fireEvent.change(await screen.findByLabelText('Your suggestion'), {
    target: { value: '  Try a weekend special.  ' },
  })
  fireEvent.click(screen.getByRole('button', { name: 'Save suggestion' }))
  expect(await screen.findByText('Suggestion saved.')).toBeInTheDocument()
  expect(apiFetchMock).toHaveBeenCalledWith(SUGGESTION, {
    method: 'PUT',
    body: { text: 'Try a weekend special.' },
  })

  page.unmount()
  openCampaign()
  const field = await screen.findByLabelText('Your suggestion')
  expect(field).toHaveValue('Try a weekend special.')
  fireEvent.change(field, { target: { value: 'Try a lunch special.' } })
  fireEvent.click(screen.getByRole('button', { name: 'Save suggestion' }))
  expect(await screen.findByText('Suggestion saved.')).toBeInTheDocument()
  expect(saved).toEqual({ text: 'Try a lunch special.' })
})

it('validates suggestion text and surfaces a save error independently of campaign actions', async () => {
  apiFetchMock.mockImplementation(async (path, init) => {
    if (path !== SUGGESTION) return waiting
    if (init?.method === 'PUT') throw new ApiError(503, { detail: 'Please try again later.' })
  })
  openCampaign()
  const field = await screen.findByLabelText('Your suggestion')
  const save = screen.getByRole('button', { name: 'Save suggestion' })
  for (const value of ['   ', 'x'.repeat(1001)]) {
    fireEvent.change(field, { target: { value } })
    fireEvent.click(save)
    expect(
      await screen.findByText('Enter an offer suggestion of 1 to 1,000 characters.'),
    ).toBeInTheDocument()
  }
  expect(apiFetchMock.mock.calls.some(([, init]) => init?.method === 'PUT')).toBe(false)
  fireEvent.change(field, { target: { value: 'A valid suggestion' } })
  fireEvent.click(save)
  expect(await screen.findByText('Please try again later.')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Accept campaign' })).toBeEnabled()
  expect(field).toHaveValue('A valid suggestion')
})

it('displays saved suggestions read-only after activation', async () => {
  apiFetchMock.mockImplementation(async (path) =>
    path === SUGGESTION ? { text: 'Try a lunch special.' } : { ...waiting, status: 'ACTIVE' },
  )
  openCampaign()
  expect(await screen.findByText('Try a lunch special.')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Save suggestion' })).not.toBeInTheDocument()
})

it('switches to the saved read-only text when the server rejects an edit after activation', async () => {
  apiFetchMock.mockImplementation(async (path, init) => {
    if (path !== SUGGESTION) return awaitingPayment
    if (init?.method === 'PUT')
      throw new ApiError(409, { detail: 'Campaign is no longer editable.' })
    return { text: 'Saved weekend idea' }
  })
  openCampaign()
  fireEvent.change(await screen.findByLabelText('Your suggestion'), {
    target: { value: 'Unsaved lunch idea' },
  })
  fireEvent.click(screen.getByRole('button', { name: 'Save suggestion' }))
  expect(await screen.findByText('Campaign is no longer editable.')).toBeInTheDocument()
  expect(screen.getByText('Saved weekend idea')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Save suggestion' })).not.toBeInTheDocument()
})

it('ignores an old suggestion response after switching campaigns', async () => {
  let finishOldSuggestion!: (value: { text: string }) => void
  const oldSuggestion = new Promise((resolve) => {
    finishOldSuggestion = resolve
  })
  apiFetchMock.mockImplementation(async (path) => {
    if (path === SUGGESTION) return oldSuggestion
    if (path.endsWith('/offer/suggestion')) return { text: 'Other idea' }
    if (path.endsWith('/43')) return { ...waiting, id: 43, name: 'Other campaign detail' }
    return waiting
  })
  openCampaign()
  expect(await screen.findByText('Loading suggestion…')).toBeInTheDocument()
  fireEvent.click(screen.getByRole('link', { name: 'Other campaign' }))
  const section = within(await screen.findByRole('region', { name: 'Suggest a follower offer' }))
  expect(await section.findByDisplayValue('Other idea')).toBeInTheDocument()
  await act(async () => finishOldSuggestion({ text: 'Old idea' }))
  expect(section.getByLabelText('Your suggestion')).toHaveValue('Other idea')
})

it('keeps an in-flight save tied to the campaign it was submitted for', async () => {
  let finishSave!: (value: { text: string }) => void
  const pendingSave = new Promise((resolve) => {
    finishSave = resolve
  })
  apiFetchMock.mockImplementation(async (path, init) => {
    if (path === SUGGESTION && init?.method === 'PUT') return pendingSave
    if (path === SUGGESTION) return undefined
    if (path.endsWith('/offer/suggestion')) return { text: 'Other idea' }
    if (path.endsWith('/43')) return { ...waiting, id: 43, name: 'Other campaign detail' }
    return waiting
  })

  openCampaign()
  fireEvent.change(await screen.findByLabelText('Your suggestion'), {
    target: { value: 'Weekend idea' },
  })
  fireEvent.click(screen.getByRole('button', { name: 'Save suggestion' }))
  expect(screen.getByRole('button', { name: 'Saving suggestion…' })).toBeDisabled()
  fireEvent.click(screen.getByRole('link', { name: 'Other campaign' }))
  const field = await screen.findByDisplayValue('Other idea')
  await act(async () => finishSave({ text: 'Weekend idea' }))
  expect(field).toHaveValue('Other idea')
  expect(screen.queryByText('Suggestion saved.')).not.toBeInTheDocument()
  expect(apiFetchMock).toHaveBeenCalledWith(SUGGESTION, {
    method: 'PUT',
    body: { text: 'Weekend idea' },
  })
})
