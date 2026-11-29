import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../api/client'
import { previewSettlement, type AdminDisputeDetail } from '../api/disputes'
import { DisputeListPage } from './DisputeListPage'
import { DisputeReviewPage } from './DisputeReviewPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const detail: AdminDisputeDetail = {
  dispute: {
    disputeId: 5,
    campaignId: 42,
    campaignName: 'Summer burgers',
    campaignStatus: 'DISPUTED',
    origin: 'REJECTION',
    status: 'OPEN',
    openedAt: '2026-11-26T10:00:00Z',
    evidenceDeadline: '2026-11-29T10:00:00Z',
    decisionDeadline: '2026-12-03T10:00:00Z',
    canAddEvidence: false,
    reason: 'Missing delivery',
    agreedPriceCents: 20000,
    creatorSharePercent: null,
    decidedAt: null,
    settledAt: null,
    settlement: null,
    evidence: [
      {
        id: 1,
        side: 'BRAND',
        text: 'The post is gone.',
        link: null,
        createdAt: '2026-11-26T11:00:00Z',
      },
      {
        id: 2,
        side: 'CREATOR',
        text: 'It was up for a day.',
        link: null,
        createdAt: '2026-11-26T12:00:00Z',
      },
    ],
  },
  brandName: 'Burger Co',
  creatorName: 'Lara',
  escrowStatus: 'FROZEN',
  latestSubmissionId: 9,
  overdue: false,
  agreement: {
    startDate: '2026-11-20',
    lastPostingDate: '2026-12-05',
    contentRequirements: 'One reel',
    screenshotsRequired: false,
    deliverables: [],
  },
}

const proof = {
  campaignId: 42,
  campaignName: 'Summer burgers',
  campaignStatus: 'DISPUTED',
  reviewDeadline: null,
  screenshotsRequired: false,
  submissions: [
    {
      id: 9,
      round: 1,
      status: 'SUBMITTED',
      createdAt: '2026-11-25T10:00:00Z',
      submittedAt: '2026-11-25T11:00:00Z',
      links: ['https://example.com/reel'],
      files: [],
    },
  ],
}

function serve(overrides: Partial<AdminDisputeDetail> = {}, decision?: unknown) {
  apiFetchMock.mockImplementation(((path: string, init?: { method?: string }) => {
    if (init?.method === 'POST')
      return decision instanceof Error ? Promise.reject(decision) : Promise.resolve(decision)
    if (path.endsWith('/proof')) return Promise.resolve(proof)
    return Promise.resolve({ ...detail, ...overrides })
  }) as never)
}

function renderPage() {
  render(
    <MemoryRouter initialEntries={['/admin/disputes/5']}>
      <Routes>
        <Route path="/admin/disputes/:id" element={<DisputeReviewPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

beforeEach(() => {
  apiFetchMock.mockReset()
})

describe('the admin reviews and decides a dispute (FR-F8.4, FR-F8.5)', () => {
  it('shows the campaign, the proof, the rejection reason and both sides evidence', async () => {
    serve()
    renderPage()

    expect(
      await screen.findByRole('heading', { name: /Dispute: Summer burgers/ }),
    ).toBeInTheDocument()
    expect(screen.getByText(/Missing delivery/)).toBeInTheDocument()
    expect(screen.getByText('The post is gone.')).toBeInTheDocument()
    expect(screen.getByText('It was up for a day.')).toBeInTheDocument()
    expect(
      await screen.findByRole('link', { name: 'https://example.com/reel' }),
    ).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/api/admin/campaigns/42/proof')
    expect(screen.getByText('FROZEN')).toBeInTheDocument()
  })

  it('previews what a share moves before it asks twice, then decides', async () => {
    const user = userEvent.setup()
    serve(
      {},
      {
        ...detail.dispute,
        status: 'DECIDED',
        creatorSharePercent: 60,
        settlement: previewSettlement(20000, 60),
      },
    )
    renderPage()

    const input = await screen.findByLabelText(/The creator's share/)
    await user.clear(input)
    await user.type(input, '60')
    expect(screen.getByText('$102.00')).toBeInTheDocument() // 12,000 less the 1,800 fee
    expect(screen.getByText('$80.00')).toBeInTheDocument() // the refund

    await user.click(screen.getByRole('button', { name: 'Decide' }))
    expect(screen.getByRole('alert')).toHaveTextContent('This is final')
    expect(apiFetchMock).not.toHaveBeenCalledWith(
      '/api/admin/disputes/5/decision',
      expect.anything(),
    )
    await user.click(screen.getByRole('button', { name: 'Yes, give the creator 60%' }))

    expect(await screen.findByText(/This decision is final/)).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/api/admin/disputes/5/decision', {
      method: 'POST',
      body: { creatorSharePercent: 60 },
    })
    expect(screen.queryByRole('button', { name: 'Decide' })).not.toBeInTheDocument()
  })

  it('shows the 409 when the dispute was decided by someone else meanwhile', async () => {
    const user = userEvent.setup()
    serve(
      {},
      new ApiError(409, { detail: 'This dispute was already decided (the creator gets 30%).' }),
    )
    renderPage()

    await user.click(await screen.findByRole('button', { name: 'Decide' }))
    await user.click(screen.getByRole('button', { name: 'Yes, give the creator 50%' }))

    expect(await screen.findByText(/already decided/)).toBeInTheDocument()
  })

  it('shows a decided dispute as final, with no way to decide again', async () => {
    serve({
      dispute: {
        ...detail.dispute,
        status: 'DECIDED',
        creatorSharePercent: 0,
        settlement: previewSettlement(20000, 0),
      },
    })
    renderPage()

    expect(await screen.findByText(/Decided: the creator gets 0%/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Decide' })).not.toBeInTheDocument()
  })

  it('flags an overdue dispute but still lets the admin decide', async () => {
    serve({ overdue: true })
    renderPage()

    expect(await screen.findByText('Overdue')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Decide' })).toBeEnabled()
  })
})

describe('the list of open disputes (FR-F8.4)', () => {
  it('lists them with a way in, and says so when there are none', async () => {
    apiFetchMock.mockResolvedValueOnce([
      {
        disputeId: 5,
        campaignId: 42,
        campaignName: 'Summer burgers',
        brandName: 'Burger Co',
        creatorName: 'Lara',
        origin: 'CANCELLATION',
        openedAt: '2026-11-26T10:00:00Z',
        evidenceDeadline: '2026-11-29T10:00:00Z',
        decisionDeadline: '2026-12-03T10:00:00Z',
        overdue: true,
        evidenceCount: 2,
        agreedPriceCents: 20000,
      },
    ] as never)
    render(
      <MemoryRouter>
        <DisputeListPage />
      </MemoryRouter>,
    )

    expect(await screen.findByText('Summer burgers')).toBeInTheDocument()
    expect(screen.getByText('Cancellation')).toBeInTheDocument()
    expect(screen.getByText('Overdue')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Review' })).toHaveAttribute(
      'href',
      '/admin/disputes/5',
    )
  })

  it('says all caught up when nothing is open', async () => {
    apiFetchMock.mockResolvedValueOnce([] as never)
    render(
      <MemoryRouter>
        <DisputeListPage />
      </MemoryRouter>,
    )

    expect(await screen.findByText(/No open disputes/)).toBeInTheDocument()
  })
})

describe('the preview matches the server arithmetic', () => {
  it.each([
    [20000, 60, { shareCents: 12000, feeCents: 1800, creatorNetCents: 10200, refundedCents: 8000 }],
    [20000, 0, { shareCents: 0, feeCents: 0, creatorNetCents: 0, refundedCents: 20000 }],
    [20000, 100, { shareCents: 20000, feeCents: 3000, creatorNetCents: 17000, refundedCents: 0 }],
    // 50% of 333 is 166.5, which rounds up to 167; 15% of 167 is 25.05, which rounds to 25.
    [333, 50, { shareCents: 167, feeCents: 25, creatorNetCents: 142, refundedCents: 166 }],
  ])('%i cents at %i%%', (price, percent, expected) => {
    expect(previewSettlement(price, percent)).toEqual(expected)
  })
})
