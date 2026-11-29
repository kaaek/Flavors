import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../api/client'
import type { Dispute } from '../api/disputes'
import { DisputePanel } from './DisputePanel'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const open: Dispute = {
  disputeId: 5,
  campaignId: 42,
  campaignName: 'Summer burgers',
  campaignStatus: 'DISPUTED',
  origin: 'REJECTION',
  status: 'OPEN',
  openedAt: '2026-11-26T10:00:00Z',
  evidenceDeadline: '2026-11-29T10:00:00Z',
  decisionDeadline: '2026-12-03T10:00:00Z',
  canAddEvidence: true,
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
      text: null,
      link: 'https://example.com/the-post',
      createdAt: '2026-11-26T12:00:00Z',
    },
  ],
}

function renderPanel(viewer: 'brand' | 'creator' = 'creator') {
  render(<DisputePanel campaignId={42} viewer={viewer} refreshKey="DISPUTED:1" />)
}

beforeEach(() => {
  apiFetchMock.mockReset()
})

describe('the dispute on a campaign (UC-F8.1)', () => {
  it('says why the payment is frozen and shows both sides evidence, labelled from the readers side', async () => {
    apiFetchMock.mockResolvedValue(open as never)
    renderPanel('creator')

    expect(await screen.findByText(/rejected your delivered work/)).toBeInTheDocument()
    expect(screen.getByText(/Missing delivery/)).toBeInTheDocument()
    expect(screen.getByText(/stays frozen until an admin decides/)).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/api/creator/campaigns/42/dispute')
    const evidence = screen.getByRole('list', { name: 'Evidence' })
    expect(evidence).toHaveTextContent('The brand')
    expect(evidence).toHaveTextContent('You')
    expect(screen.getByRole('link', { name: 'https://example.com/the-post' })).toHaveAttribute(
      'href',
      'https://example.com/the-post',
    )
  })

  it('adds evidence for the readers side and shows the updated dispute', async () => {
    const user = userEvent.setup()
    const added = {
      ...open,
      evidence: [
        ...open.evidence,
        {
          id: 3,
          side: 'CREATOR',
          text: 'I posted it.',
          link: null,
          createdAt: '2026-11-26T13:00:00Z',
        },
      ],
    }
    apiFetchMock.mockImplementation(((_path: string, init?: { method?: string }) =>
      Promise.resolve(init?.method === 'POST' ? added : open)) as never)
    renderPanel('creator')

    await user.type(await screen.findByLabelText(/Your evidence/), 'I posted it.')
    await user.click(screen.getByRole('button', { name: 'Add evidence' }))

    expect(await screen.findByText('I posted it.')).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/api/creator/campaigns/42/dispute/evidence', {
      method: 'POST',
      body: { text: 'I posted it.', link: null },
    })
    expect(screen.getByLabelText(/Your evidence/)).toHaveValue('')
  })

  it('does not offer the form once the three days have passed', async () => {
    apiFetchMock.mockResolvedValue({ ...open, canAddEvidence: false } as never)
    renderPanel('brand')

    expect(await screen.findByText(/three days for evidence have passed/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Add evidence' })).not.toBeInTheDocument()
  })

  it('shows the server message when evidence is refused', async () => {
    const user = userEvent.setup()
    apiFetchMock.mockImplementation(((_path: string, init?: { method?: string }) =>
      init?.method === 'POST'
        ? Promise.reject(new ApiError(409, { detail: 'The three days for evidence have passed.' }))
        : Promise.resolve(open)) as never)
    renderPanel('brand')

    await user.type(await screen.findByLabelText(/Your evidence/), 'Late')
    await user.click(screen.getByRole('button', { name: 'Add evidence' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('three days for evidence')
  })

  it('shows the final decision and what it moved', async () => {
    apiFetchMock.mockResolvedValue({
      ...open,
      status: 'DECIDED',
      canAddEvidence: false,
      creatorSharePercent: 60,
      decidedAt: '2026-11-28T10:00:00Z',
      settledAt: '2026-11-28T10:05:00Z',
      settlement: {
        shareCents: 12000,
        feeCents: 1800,
        creatorNetCents: 10200,
        refundedCents: 8000,
      },
    } as never)
    renderPanel('brand')

    expect(await screen.findByText(/the creator gets 60% of the payment/)).toBeInTheDocument()
    expect(screen.getByText('$102.00')).toBeInTheDocument()
    expect(screen.getByText('$80.00')).toBeInTheDocument()
    expect(screen.getByText(/The decision is final/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Add evidence' })).not.toBeInTheDocument()
  })

  it('renders nothing when the campaign has no dispute', async () => {
    apiFetchMock.mockRejectedValue(new ApiError(404, { title: 'Dispute not found' }))
    renderPanel('brand')

    await waitFor(() => expect(apiFetchMock).toHaveBeenCalled())
    expect(screen.queryByRole('region', { name: 'Dispute' })).not.toBeInTheDocument()
  })
})
