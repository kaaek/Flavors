import { fireEvent, render, screen } from '@testing-library/react'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import { CreatorPortfolioPage } from './CreatorPortfolioPage'
import type { CreatorPortfolio } from '../api/creatorPortfolio'

vi.mock('../api/client', async (original) => ({
  ...(await original<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const fetchMock = vi.mocked(apiFetch)
const base: CreatorPortfolio = {
  creatorId: 7,
  displayName: 'Layla Eats',
  bio: 'Food creator',
  foodCategory: 'Burgers',
  location: 'Beirut',
  priceMinCents: 5000,
  priceMaxCents: 20000,
  socialAccounts: [
    {
      platform: 'instagram',
      followers: 12000,
      engagementRate: 3.5,
      lastPulledAt: '2026-11-01T12:00:00Z',
    },
  ],
  featuredCampaigns: [
    { campaignId: 2, name: 'Burger launch', verified: true, redemptions: 4, roiPercent: 35 },
  ],
  averageRating: 4.5,
  reviewCount: 1,
  reviews: [{ rating: 5, text: 'Excellent', createdAt: '2026-11-02T12:00:00Z' }],
}
function open(data: CreatorPortfolio) {
  fetchMock.mockResolvedValue(data)
  render(
    <MemoryRouter initialEntries={['/brand/creators/7/portfolio']}>
      <Routes>
        <Route path="/brand/creators/:creatorId/portfolio" element={<CreatorPortfolioPage />} />
      </Routes>
    </MemoryRouter>,
  )
}
beforeEach(() => {
  fetchMock.mockReset()
})
describe('EEC-35 creator portfolio', () => {
  it('TC-F1.1.1 shows profile, social metrics, verified campaign ROI and reviews', async () => {
    open(base)
    expect(await screen.findByRole('heading', { name: 'Layla Eats' })).toBeInTheDocument()
    expect(screen.getByText(/Followers:\s*12,000/)).toBeInTheDocument()
    expect(screen.getByText('Verified result')).toBeInTheDocument()
    expect(screen.getByText('ROI: 35%')).toBeInTheDocument()
    expect(screen.getByText('Excellent')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith('/api/brand/creators/7/portfolio')
  })
  it('TC-F1.1.2 does not label a zero-redemption campaign verified', async () => {
    open({
      ...base,
      featuredCampaigns: [
        { campaignId: 2, name: 'Burger launch', verified: false, redemptions: 0, roiPercent: null },
      ],
    })
    expect(await screen.findByText('Not verified')).toBeInTheDocument()
    expect(screen.queryByText('Verified result')).not.toBeInTheDocument()
    expect(screen.getByText('ROI: Not available')).toBeInTheDocument()
  })
  it('TC-F1.1.3 shows campaign and review empty states without hiding profile', async () => {
    open({ ...base, featuredCampaigns: [], reviews: [], reviewCount: 0, averageRating: null })
    expect(await screen.findByText('No completed featured campaigns yet.')).toBeInTheDocument()
    expect(screen.getByText('No reviews yet.')).toBeInTheDocument()
    expect(screen.getByText('Beirut')).toBeInTheDocument()
  })
  it('does not show the previous creator when switching profiles', async () => {
    const sara = {
      ...base,
      creatorId: 8,
      displayName: 'Sara Foodie',
    }

    fetchMock.mockImplementation((path: string) =>
      Promise.resolve(
        path.endsWith('/warnings') ? [] : path.includes('/creators/8/') ? sara : base,
      ),
    )

    render(
      <MemoryRouter initialEntries={['/brand/creators/7/portfolio']}>
        <Link to="/brand/creators/8/portfolio">View Sara</Link>
        <Routes>
          <Route path="/brand/creators/:creatorId/portfolio" element={<CreatorPortfolioPage />} />
        </Routes>
      </MemoryRouter>,
    )

    // First creator loads successfully.
    expect(await screen.findByRole('heading', { name: 'Layla Eats' })).toBeInTheDocument()

    // Navigate without refreshing the page.
    fireEvent.click(screen.getByRole('link', { name: 'View Sara' }))

    // Old creator's information must disappear immediately.
    expect(screen.getByRole('status')).toHaveTextContent('Loading creator portfolio')
    expect(screen.queryByText('Layla Eats')).not.toBeInTheDocument()

    // New creator loads successfully.
    expect(await screen.findByRole('heading', { name: 'Sara Foodie' })).toBeInTheDocument()

    expect(fetchMock).toHaveBeenCalledWith('/api/brand/creators/8/portfolio')
  })

  // F5 / FR-F9.2: the warning is on the creator's profile for brands too; only the date, not the campaign.
  it("shows the creator's warnings to the brand, without naming any campaign", async () => {
    fetchMock.mockImplementation((path: string) =>
      Promise.resolve(
        path === '/api/brand/creators/7/warnings' ? [{ createdAt: '2026-12-01T10:00:00Z' }] : base,
      ),
    )
    render(
      <MemoryRouter initialEntries={['/brand/creators/7/portfolio']}>
        <Routes>
          <Route path="/brand/creators/:creatorId/portfolio" element={<CreatorPortfolioPage />} />
        </Routes>
      </MemoryRouter>,
    )

    const warning = await screen.findByRole('region', { name: 'Warnings on this profile' })
    expect(warning).toHaveTextContent('cancelled a campaign after accepting it')
    expect(warning).toHaveTextContent('2026')
  })

  it('shows no warnings box for a creator without warnings', async () => {
    fetchMock.mockImplementation((path: string) =>
      Promise.resolve(path.endsWith('/warnings') ? [] : base),
    )
    render(
      <MemoryRouter initialEntries={['/brand/creators/7/portfolio']}>
        <Routes>
          <Route path="/brand/creators/:creatorId/portfolio" element={<CreatorPortfolioPage />} />
        </Routes>
      </MemoryRouter>,
    )
    await screen.findByRole('heading', { name: 'Layla Eats' })
    expect(screen.queryByRole('region', { name: /Warnings/ })).not.toBeInTheDocument()
  })
})
