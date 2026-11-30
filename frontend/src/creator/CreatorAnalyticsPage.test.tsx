import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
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

beforeEach(() => {
  fetchMock.mockReset()
})
afterEach(() => {
  vi.restoreAllMocks()
})

function showPage(id?: number) {
  return render(
    <MemoryRouter initialEntries={[`/creator/analytics${id ? `?campaign=${id}` : ''}`]}>
      <CreatorAnalyticsPage />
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

it('shows a dash and a refunded note when the campaign was refunded', async () => {
  fetchMock.mockResolvedValueOnce(campaigns).mockResolvedValueOnce({
    status: 'COMPLETED',
    engagement,
    results: { redemptions: 5, revenueCents: 50000, roiPercent: null, refunded: true },
  })
  showPage(1)
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  expect(await panel.findByText('$500.00')).toBeInTheDocument()
  expect(panel.getByText('—')).toBeInTheDocument()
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
