import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import { CreatorAnalyticsPage } from './CreatorAnalyticsPage'

vi.mock('../api/client', () => ({ apiFetch: vi.fn() }))
const fetchMock = vi.mocked(apiFetch)
const campaigns = [
  { id: 1, name: 'Summer launch', status: 'ACTIVE' },
  { id: 2, name: 'Autumn launch', status: 'DISPUTED' },
  { id: 3, name: 'Winter launch', status: 'CANCELLED' },
  { id: 4, name: 'Spring launch', status: 'REJECTED' },
]
const engagement = { views: 1200, likes: 96, comments: 14, shares: 8 }
const results = { redemptions: 5, revenueCents: 50000, roiPercent: 66.7 }
const completed = { id: 5, name: 'Completed launch', status: 'COMPLETED' }
const noRedemptions = { id: 6, name: 'Quiet launch', status: 'COMPLETED' }

beforeEach(() => {
  fetchMock.mockReset()
})
afterEach(() => {
  vi.restoreAllMocks()
})

function showPage(id?: number, completedOnly = false) {
  const params = new URLSearchParams()
  if (completedOnly) params.set('view', 'completed')
  if (id) params.set('campaign', String(id))
  return render(
    <MemoryRouter initialEntries={[`/creator/analytics?${params}`]}>
      <Routes>
        <Route path="/creator/analytics" element={<CreatorAnalyticsPage />} />
        <Route path="/creator/portfolio" element={<h1>Manage portfolio</h1>} />
      </Routes>
    </MemoryRouter>,
  )
}

it('lists all campaign statuses and shows only aggregate figures after selection', async () => {
  fetchMock.mockResolvedValueOnce(campaigns).mockResolvedValueOnce({
    status: 'ACTIVE',
    engagement,
    results,
  })
  showPage()

  const user = userEvent.setup()
  const launch = await screen.findByRole('link', { name: 'Summer launch' })
  const table = within(screen.getByRole('table'))
  expect(table.getByText('Active')).toBeInTheDocument()
  expect(table.getByText('Disputed')).toBeInTheDocument()
  expect(table.getByText('Cancelled')).toBeInTheDocument()
  expect(table.getByText('Rejected')).toBeInTheDocument()
  await user.click(launch)

  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('$500.00')).toBeInTheDocument()
  for (const value of ['66.7%', '5', '1,200', '96', '14', '8']) {
    expect(panel.getByText(value)).toBeInTheDocument()
  }
  expect(panel.queryByText(/discount|bill amount|phone|brand cost/i)).not.toBeInTheDocument()
  expect(panel.queryByText('Verified')).not.toBeInTheDocument()
  expect(panel.queryByRole('link', { name: 'Manage portfolio' })).not.toBeInTheDocument()
})

it('displays dispute results so far', async () => {
  fetchMock.mockResolvedValueOnce(campaigns).mockResolvedValueOnce({
    status: 'DISPUTED',
    engagement,
    results,
  })
  showPage(2)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(panel.getByText('Disputed')).toBeInTheDocument()
  expect(await panel.findByText('$500.00')).toBeInTheDocument()
  expect(panel.queryByText('Verified')).not.toBeInTheDocument()
})

it.each([
  [3, 'CANCELLED'],
  [4, 'REJECTED'],
])('shows only engagement for campaign %d', async (id, status) => {
  fetchMock.mockResolvedValueOnce(campaigns).mockResolvedValueOnce({ status, engagement })
  showPage(id)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('1,200')).toBeInTheDocument()
  expect(panel.queryByText('Redemptions')).not.toBeInTheDocument()
  expect(panel.queryByText('Attributed revenue')).not.toBeInTheDocument()
  expect(panel.queryByText('ROI')).not.toBeInTheDocument()
  expect(panel.queryByText('Verified')).not.toBeInTheDocument()
})

it('shows zero redemptions and revenue with a dash for ROI', async () => {
  fetchMock.mockResolvedValueOnce(campaigns).mockResolvedValueOnce({
    status: 'ACTIVE',
    engagement,
    results: { redemptions: 0, revenueCents: 0, roiPercent: null },
  })
  showPage(1)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('$0.00')).toBeInTheDocument()
  expect(panel.getByText('0')).toBeInTheDocument()
  expect(panel.getByText('—')).toBeInTheDocument()
})

it('shows a completed campaign with zero redemptions and lets the creator manage featuring', async () => {
  fetchMock.mockResolvedValueOnce([noRedemptions]).mockResolvedValueOnce({
    status: 'COMPLETED',
    engagement,
    results: { redemptions: 0, revenueCents: 0, roiPercent: null },
  })
  showPage(noRedemptions.id, true)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('$0.00')).toBeInTheDocument()
  expect(panel.getByText('0')).toBeInTheDocument()
  expect(panel.getByText('—')).toBeInTheDocument()
  expect(panel.queryByText('Verified')).not.toBeInTheDocument()
  await userEvent.setup().click(panel.getByRole('link', { name: 'Manage portfolio' }))
  expect(screen.getByRole('heading', { name: 'Manage portfolio' })).toBeInTheDocument()
})

it('filters to completed campaigns and displays verified aggregate results', async () => {
  fetchMock.mockResolvedValueOnce([...campaigns, completed]).mockResolvedValueOnce({
    status: 'COMPLETED',
    engagement,
    results,
  })
  showPage()
  const user = userEvent.setup()
  await screen.findByRole('link', { name: completed.name })
  const completedView = screen.getByRole('link', { name: 'Completed campaigns' })
  await user.click(completedView)
  expect(completedView).toHaveAttribute('aria-current', 'page')
  for (const { name } of campaigns) {
    expect(screen.queryByRole('link', { name })).not.toBeInTheDocument()
  }
  await user.click(screen.getByRole('link', { name: completed.name }))
  const panel = within(screen.getByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('Verified')).toBeInTheDocument()
  for (const value of ['$500.00', '66.7%', '5', '1,200', '96', '14', '8']) {
    expect(panel.getByText(value)).toBeInTheDocument()
  }
  expect(completedView).toHaveAttribute('aria-current', 'page')
  await user.click(screen.getByRole('link', { name: 'All campaigns' }))
  for (const { name } of campaigns) {
    expect(screen.getByRole('link', { name })).toBeInTheDocument()
  }
})

it('does not show Verified when a completed summary has a non-completed detail response', async () => {
  fetchMock.mockResolvedValueOnce([completed]).mockResolvedValueOnce({
    status: 'DISPUTED',
    engagement,
    results,
  })
  showPage(completed.id, true)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('$500.00')).toBeInTheDocument()
  expect(panel.getByText('Disputed')).toBeInTheDocument()
  expect(panel.queryByText('Verified')).not.toBeInTheDocument()
})

it('shows a completed-view empty state and does not fetch a disputed selection', async () => {
  fetchMock.mockResolvedValueOnce(campaigns)
  showPage(2, true)
  expect(screen.getByText(/loading campaigns/i)).toHaveAttribute('aria-busy', 'true')
  expect(await screen.findByText('No completed campaigns yet.')).toBeInTheDocument()
  expect(screen.getByRole('alert')).toHaveTextContent('Campaign not found.')
  expect(fetchMock).toHaveBeenCalledTimes(1)
})

it('shows an error if the campaign list is unavailable', async () => {
  fetchMock.mockRejectedValueOnce(new Error('Unavailable'))
  showPage(undefined, true)
  expect(await screen.findByRole('alert')).toHaveTextContent('Could not load your campaigns.')
  expect(screen.queryByText('No completed campaigns yet.')).not.toBeInTheDocument()
})

it('clears the previous results immediately when a new selection fails to load', async () => {
  let failResults!: (error: Error) => void
  const nextResults = new Promise<never>((_, reject) => {
    failResults = reject
  })
  fetchMock
    .mockResolvedValueOnce([completed, noRedemptions])
    .mockResolvedValueOnce({ status: 'COMPLETED', engagement, results })
    .mockReturnValueOnce(nextResults)
  showPage(completed.id, true)
  expect(await screen.findByText('Verified')).toBeInTheDocument()

  await userEvent.setup().click(screen.getByRole('link', { name: noRedemptions.name }))
  const panel = within(screen.getByRole('region', { name: 'Campaign results' }))
  expect(panel.getByRole('heading', { name: noRedemptions.name })).toBeInTheDocument()
  expect(panel.getByText(/loading campaign results/i)).toHaveAttribute('aria-busy', 'true')
  expect(panel.queryByText('$500.00')).not.toBeInTheDocument()
  expect(panel.queryByText('Verified')).not.toBeInTheDocument()
  failResults(new Error('Unavailable'))
  expect(await panel.findByRole('alert')).toHaveTextContent('Could not load campaign results.')
})

it('shows a dash and a refunded note when the campaign was refunded', async () => {
  fetchMock.mockResolvedValueOnce([completed]).mockResolvedValueOnce({
    status: 'COMPLETED',
    engagement,
    results: { redemptions: 5, revenueCents: 50000, roiPercent: null, refunded: true },
  })
  showPage(completed.id, true)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('$500.00')).toBeInTheDocument()
  expect(panel.getByText('—')).toBeInTheDocument()
  expect(panel.getByText('Verified')).toBeInTheDocument()
  expect(
    panel.getByText('This campaign was refunded, so no ROI is calculated.'),
  ).toBeInTheDocument()
})

it('refreshes a selected campaign within one minute and stops polling after unmount', async () => {
  const callbacks: Array<() => void> = []
  const interval = vi.spyOn(window, 'setInterval').mockImplementation(((
    handler: () => void,
    delay: number,
  ) => {
    if (delay === 30_000) callbacks.push(handler)
    return callbacks.length
  }) as typeof window.setInterval)
  const clear = vi.spyOn(window, 'clearInterval')
  fetchMock.mockImplementation(async (path) =>
    path.endsWith('/campaigns/analytics') ? campaigns : { status: 'ACTIVE', engagement, results },
  )
  const page = showPage(1)
  expect(await screen.findByText('$500.00')).toBeInTheDocument()
  expect(callbacks).toHaveLength(2)
  expect(interval).toHaveBeenCalledWith(expect.any(Function), 30_000)

  fetchMock.mockImplementation(async (path) =>
    path.endsWith('/campaigns/analytics')
      ? campaigns
      : { status: 'ACTIVE', engagement, results: { ...results, revenueCents: 60000 } },
  )
  await act(async () => callbacks.forEach((callback) => callback()))
  expect(screen.getByText('$600.00')).toBeInTheDocument()

  page.unmount()
  expect(clear).toHaveBeenCalledWith(1)
  expect(clear).toHaveBeenCalledWith(2)
})
