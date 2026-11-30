import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { BrandCampaignAnalytics, BrandCampaignListItem } from '../api/brandAnalytics'
import { ApiError, apiFetch } from '../api/client'
import type { Offer } from '../api/offers'
import type { Escrow } from '../api/payments'
import { formatWhen } from '../proof/dates'
import { BrandAnalyticsPage } from './BrandAnalyticsPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const campaigns: BrandCampaignListItem[] = [
  {
    id: 42,
    name: 'Summer menu launch',
    status: 'ACTIVE',
    creatorName: 'Nour Haddad',
    past: false,
    updatedAt: '2030-01-02T10:00:00Z',
  },
  {
    id: 43,
    name: 'Autumn tasting',
    status: 'DISPUTED',
    creatorName: 'Rami Saad',
    past: false,
    updatedAt: '2030-01-01T10:00:00Z',
  },
  {
    id: 44,
    name: 'Winter brunch',
    status: 'CANCELLED',
    creatorName: null,
    past: true,
    updatedAt: '2029-12-20T10:00:00Z',
  },
]

const phones = ['+961 •• ••• 123', '+961 •• ••• 456', '+961 •• ••• 789']

/** TC-F13.1.1: creator price $200, a 20% offer and 5 redemptions on $100 bills. */
const analytics: BrandCampaignAnalytics = {
  campaignId: 42,
  name: 'Summer menu launch',
  status: 'ACTIVE',
  creator: { id: 3, displayName: 'Nour Haddad' },
  agreedPriceCents: 20000,
  engagement: {
    views: 1200,
    likes: 300,
    comments: 40,
    shares: 12,
    lastUpdatedAt: '2030-01-02T09:00:00Z',
    accountConnected: true,
  },
  results: {
    redemptions: 5,
    revenueCents: 50000,
    discountCents: 10000,
    costCents: 30000,
    costPerRedemptionCents: 6000,
    roiPercent: 66.7,
    qrCodesIssued: 9,
    refunded: false,
  },
  branches: [
    {
      branchId: 11,
      name: 'Hamra',
      redemptions: 3,
      revenueCents: 30000,
      discountCents: 6000,
      costCents: 18000,
      costPerRedemptionCents: 6000,
      roiPercent: 66.7,
    },
    {
      branchId: 12,
      name: 'Achrafieh',
      redemptions: 2,
      revenueCents: 20000,
      discountCents: 4000,
      costCents: 12000,
      costPerRedemptionCents: 6000,
      roiPercent: 66.7,
    },
    {
      branchId: 13,
      name: 'Verdun',
      redemptions: 0,
      revenueCents: 0,
      discountCents: 0,
      costCents: 0,
      costPerRedemptionCents: null,
      roiPercent: null,
    },
  ],
  recentRedemptions: phones.map((phone, index) => ({
    redeemedAt: `2030-01-02T0${8 - index}:00:00Z`,
    branchName: index === 0 ? 'Hamra' : 'Achrafieh',
    billCents: 10000,
    discountCents: 2000,
    phone,
  })),
}

const escrow: Escrow = {
  campaignId: 42,
  status: 'HELD',
  amountCents: 20000,
  heldAt: '2030-01-01T12:00:00Z',
  releasedAt: null,
  updatedAt: '2030-01-01T12:00:00Z',
  feeCents: null,
  creatorNetCents: null,
  payoutStatus: null,
  authorizationSource: null,
  authorizedAt: null,
  submittedAt: null,
  confirmedAt: null,
  simulated: null,
  payoutAvailable: false,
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

const offer: Offer = {
  id: 7,
  campaignId: 42,
  creatorId: 3,
  discountPercent: 20,
  expiresOn: '2030-02-01',
  expiresAt: '2030-02-01T21:59:59Z',
  validDays: ['MONDAY'],
  validFrom: null,
  validTo: null,
  allBranches: true,
  branchIds: [],
  minPurchaseCents: 0,
  maxRedemptions: null,
  perPersonLimit: 1,
  redemptions: 5,
  state: 'LIVE',
  editable: false,
  updatedAt: '2030-01-01T12:00:00Z',
}

/** What the fake server answers for each path; an Error is thrown, a missing escrow or offer fails. */
interface Answers {
  list?: BrandCampaignListItem[] | Error
  analytics?: BrandCampaignAnalytics | Error
  escrow?: Escrow
  offer?: Offer
}

function serve(answers: Answers) {
  apiFetchMock.mockImplementation((path: string) => {
    const answer =
      path === '/api/brand/campaigns/analytics'
        ? answers.list
        : path.endsWith('/analytics')
          ? answers.analytics
          : path.endsWith('/escrow')
            ? answers.escrow
            : path.endsWith('/offer')
              ? answers.offer
              : undefined
    if (answer === undefined) return Promise.reject(new Error(`no answer for ${path}`))
    return answer instanceof Error ? Promise.reject(answer) : Promise.resolve(answer)
  })
}

function showPage(id?: number) {
  return render(
    <MemoryRouter initialEntries={[`/brand/analytics${id ? `?campaign=${id}` : ''}`]}>
      <BrandAnalyticsPage />
    </MemoryRouter>,
  )
}

async function resultsPanel() {
  const panel = within(await screen.findByRole('region', { name: 'Campaign results' }))
  await panel.findByRole('heading', { name: 'Summer menu launch' })
  return panel
}

beforeEach(() => {
  apiFetchMock.mockReset()
})
afterEach(() => {
  vi.restoreAllMocks()
  Reflect.deleteProperty(document, 'hidden')
})

it('TC-F13.1.1: shows revenue, cost, ROI and cost per redemption of the campaign', async () => {
  serve({ list: campaigns, analytics })
  showPage(42)

  const panel = await resultsPanel()
  const tiles = within(panel.getByRole('group', { name: 'Results' }))
  expect(tiles.getByText('5')).toBeInTheDocument()
  expect(tiles.getByText('$500.00')).toBeInTheDocument()
  expect(tiles.getByText('$300.00')).toBeInTheDocument()
  expect(tiles.getByText('$200.00 creator + $100.00 discounts')).toBeInTheDocument()
  expect(tiles.getByText('66.7%')).toBeInTheDocument()
  expect(tiles.getByText('$60.00')).toBeInTheDocument()
  expect(tiles.getByText('9')).toBeInTheDocument()
  expect(apiFetchMock).toHaveBeenCalledWith('/api/brand/campaigns/42/analytics')

  const engagement = within(panel.getByRole('group', { name: 'Engagement' }))
  for (const value of ['1,200', '300', '40', '12']) {
    expect(engagement.getByText(value)).toBeInTheDocument()
  }
})

it('TC-F13.1.2: shows zero results and a dash for ROI and cost per redemption with no redemption', async () => {
  serve({
    list: campaigns,
    analytics: {
      ...analytics,
      results: {
        redemptions: 0,
        revenueCents: 0,
        discountCents: 0,
        costCents: 20000,
        costPerRedemptionCents: null,
        roiPercent: null,
        qrCodesIssued: 0,
        refunded: false,
      },
      branches: [],
      recentRedemptions: [],
    },
  })
  showPage(42)

  const panel = await resultsPanel()
  const tiles = within(panel.getByRole('group', { name: 'Results' }))
  expect(tiles.getAllByText('0')).toHaveLength(2)
  expect(tiles.getByText('$0.00')).toBeInTheDocument()
  expect(tiles.getByText('$200.00')).toBeInTheDocument()
  expect(tiles.getAllByText('—')).toHaveLength(2)
  expect(tiles.getByText('Shows once a diner redeems.')).toBeInTheDocument()
  expect(panel.getByText('No redemptions yet.')).toBeInTheDocument()
})

// Review of EEC-51: the shared Roi uses the cost after any refund; a full refund has no ROI.
it('says a fully refunded campaign has no ROI and shows the cost that is left', async () => {
  serve({
    list: campaigns,
    analytics: {
      ...analytics,
      status: 'CANCELLED',
      results: {
        ...analytics.results,
        costCents: 10000,
        costPerRedemptionCents: 2000,
        roiPercent: null,
        refunded: true,
      },
    },
  })
  showPage(42)

  const panel = await resultsPanel()
  const tiles = within(panel.getByRole('group', { name: 'Results' }))
  expect(
    tiles.getByText('This campaign was refunded, so no ROI is calculated.'),
  ).toBeInTheDocument()
  expect(tiles.getByText('$0.00 creator + $100.00 discounts')).toBeInTheDocument()
  expect(tiles.getByText('$20.00')).toBeInTheDocument()
})

it('shows redemptions, revenue, cost per redemption and ROI for each branch', async () => {
  serve({ list: campaigns, analytics })
  showPage(42)

  const panel = await resultsPanel()
  const table = panel.getByRole('table', { name: 'By branch' })
  const rows = within(table).getAllByRole('row').slice(1)
  expect(
    rows.map((row) =>
      within(row)
        .getAllByRole('cell')
        .map((cell) => cell.textContent),
    ),
  ).toEqual([
    ['Hamra', '3', '$300.00', '$180.00', '$60.00', '66.7%'],
    ['Achrafieh', '2', '$200.00', '$120.00', '$60.00', '66.7%'],
    ['Verdun', '0', '$0.00', '$0.00', '—', '—'],
  ])
})

it('TC-F13.1.4: shows the last engagement figures with when they were read once the account is disconnected', async () => {
  serve({
    list: campaigns,
    analytics: { ...analytics, engagement: { ...analytics.engagement, accountConnected: false } },
  })
  showPage(42)

  const panel = await resultsPanel()
  expect(within(panel.getByRole('group', { name: 'Engagement' })).getByText('1,200')).toBeVisible()
  const note = panel.getByText(/account is disconnected/)
  expect(note).toHaveTextContent(`Last updated ${formatWhen('2030-01-02T09:00:00Z')}.`)
})

it('does not warn about the account while it is connected', async () => {
  serve({ list: campaigns, analytics })
  showPage(42)

  const panel = await resultsPanel()
  expect(panel.queryByText(/account is disconnected/)).not.toBeInTheDocument()
  expect(panel.getByText(`Last updated ${formatWhen('2030-01-02T09:00:00Z')}.`)).toBeInTheDocument()
})

it('TC-F13.1.5: lists cancelled campaigns under Past and disputed ones under Current, with their status', async () => {
  serve({ list: campaigns, analytics })
  showPage()

  const past = within(await screen.findByRole('table', { name: 'Past' }))
  expect(past.getByRole('link', { name: 'Winter brunch' })).toBeInTheDocument()
  expect(past.getByText('Cancelled')).toBeInTheDocument()
  expect(past.queryByText('Autumn tasting')).not.toBeInTheDocument()

  const current = within(screen.getByRole('table', { name: 'Current' }))
  expect(current.getByRole('link', { name: 'Autumn tasting' })).toBeInTheDocument()
  expect(current.getByText('Disputed')).toBeInTheDocument()
  expect(current.getByText('Active')).toBeInTheDocument()
  expect(current.queryByText('Winter brunch')).not.toBeInTheDocument()
})

it('opens the figures of the campaign chosen in the list', async () => {
  serve({ list: campaigns, analytics })
  showPage()
  const user = userEvent.setup()

  await user.click(await screen.findByRole('link', { name: 'Summer menu launch' }))

  const panel = await resultsPanel()
  expect(panel.getByText('66.7%', { selector: '.fl-stat__value' })).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Summer menu launch' })).toHaveAttribute(
    'aria-current',
    'true',
  )
})

it('TC-F13.1.6: lists redemptions with the masked phone numbers as the server sends them', async () => {
  serve({ list: campaigns, analytics })
  showPage(42)

  const panel = await resultsPanel()
  const table = within(panel.getByRole('table', { name: 'Recent redemptions' }))
  for (const phone of phones) {
    expect(table.getByText(phone)).toHaveClass('mask')
  }
  expect(table.getAllByText('$100.00')).toHaveLength(3)
  expect(table.getAllByText('$20.00')).toHaveLength(3)
  expect(table.getByText(formatWhen('2030-01-02T08:00:00Z'))).toBeInTheDocument()
  expect(panel.getByText('Showing the latest 3 of 5.')).toBeInTheDocument()
})

it('shows the escrow status and the offer of the campaign', async () => {
  serve({ list: campaigns, analytics, escrow, offer })
  showPage(42)

  const payment = within(await screen.findByRole('region', { name: 'Payment' }))
  expect(payment.getByText('Held')).toBeInTheDocument()
  expect(payment.getByText('$200.00')).toBeInTheDocument()

  const offerCard = within(screen.getByRole('region', { name: 'Follower offer' }))
  expect(offerCard.getByText('Live')).toBeInTheDocument()
  expect(offerCard.getByText('20%')).toBeInTheDocument()
  expect(offerCard.getByRole('link', { name: 'View the offer' })).toHaveAttribute(
    'href',
    '/brand/campaigns/42/offer',
  )
})

it('leaves out the payment and the offer when they cannot be loaded', async () => {
  serve({ list: campaigns, analytics })
  showPage(42)

  await resultsPanel()
  expect(screen.queryByRole('region', { name: 'Payment' })).not.toBeInTheDocument()
  expect(screen.queryByRole('region', { name: 'Follower offer' })).not.toBeInTheDocument()
})

it('refreshes the list and the chosen campaign every 30 seconds while the tab is visible', async () => {
  const callbacks: Array<() => void> = []
  const interval = vi.spyOn(window, 'setInterval').mockImplementation(((
    handler: () => void,
    delay: number,
  ) => {
    if (delay === 30_000) callbacks.push(handler)
    return callbacks.length
  }) as typeof window.setInterval)
  const clear = vi.spyOn(window, 'clearInterval')
  serve({ list: campaigns, analytics })
  const page = showPage(42)
  const panel = await resultsPanel()
  expect(callbacks).toHaveLength(2)
  expect(interval).toHaveBeenCalledWith(expect.any(Function), 30_000)

  // A sixth diner redeems a $100 bill.
  serve({
    list: campaigns,
    analytics: {
      ...analytics,
      results: { ...analytics.results, redemptions: 6, revenueCents: 60000 },
    },
  })
  await act(async () => callbacks.forEach((callback) => callback()))
  const tiles = within(panel.getByRole('group', { name: 'Results' }))
  expect(await tiles.findByText('$600.00')).toBeInTheDocument()
  expect(tiles.getByText('6')).toBeInTheDocument()

  // No reads while the tab is hidden.
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => true })
  const calls = apiFetchMock.mock.calls.length
  await act(async () => callbacks.forEach((callback) => callback()))
  expect(apiFetchMock.mock.calls.length).toBe(calls)

  page.unmount()
  expect(clear).toHaveBeenCalledWith(1)
  expect(clear).toHaveBeenCalledWith(2)
})

it('says when analytics are unavailable and loads them again on Try again', async () => {
  serve({
    list: campaigns,
    analytics: new ApiError(503, { detail: 'Campaign analytics are temporarily unavailable.' }),
  })
  showPage(42)
  const user = userEvent.setup()

  const alert = await screen.findByRole('alert')
  expect(alert).toHaveTextContent('Campaign analytics are temporarily unavailable.')
  expect(within(alert).getByRole('link', { name: 'Back to campaigns' })).toHaveAttribute(
    'href',
    '/brand/campaigns',
  )

  serve({ list: campaigns, analytics })
  await user.click(within(alert).getByRole('button', { name: 'Try again' }))
  await resultsPanel()
  expect(screen.queryByRole('alert')).not.toBeInTheDocument()
})

it('says when the campaign is not one of the brand', async () => {
  serve({ list: campaigns, analytics: new ApiError(404, {}) })
  showPage(99)

  const alert = await screen.findByRole('alert')
  expect(alert).toHaveTextContent('Campaign not found.')
  expect(within(alert).queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument()
})

it('shows an empty state when the brand has no campaigns', async () => {
  serve({ list: [] })
  showPage()

  expect(await screen.findByRole('heading', { name: 'No campaigns yet' })).toBeInTheDocument()
  expect(screen.queryByRole('table')).not.toBeInTheDocument()
})
