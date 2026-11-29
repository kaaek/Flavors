import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../api/client'
import { showsCancellation, type CancellationOptions } from '../api/cancellation'
import { CancelCampaignPanel } from './CancelCampaignPanel'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const base: CancellationOptions = {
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

/** The read answers with `options`; the cancel and the extension answer with `post`. */
function serve(options: CancellationOptions, post: unknown = {}) {
  apiFetchMock.mockImplementation(
    (_path: string, init?: { method?: string }) =>
      Promise.resolve(init?.method === 'POST' ? post : options) as never,
  )
}

function renderPanel(viewer: 'brand' | 'creator' = 'brand', onChanged = vi.fn()) {
  render(
    <CancelCampaignPanel
      campaignId={42}
      viewer={viewer}
      refreshKey="ACTIVE:1"
      onChanged={onChanged}
    />,
  )
  return onChanged
}

beforeEach(() => {
  apiFetchMock.mockReset()
})

describe('what the Cancel button says (UC-F9.1 stage rules)', () => {
  it('tells the brand it is refunded in full and warned when work has not started', async () => {
    serve(base)
    renderPanel('brand')

    expect(await screen.findByText(/your payment is refunded in full/)).toBeInTheDocument()
    expect(screen.getByText(/A warning is added to your brand profile/)).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/api/brand/campaigns/42/cancellation')
  })

  it('tells the creator the brand is refunded and that she is warned', async () => {
    serve(base)
    renderPanel('creator')

    expect(await screen.findByText(/the brand is refunded in full/)).toBeInTheDocument()
    expect(screen.getByText(/warning is added to your creator profile/)).toBeInTheDocument()
    expect(apiFetchMock).toHaveBeenCalledWith('/api/creator/campaigns/42/cancellation')
  })

  it('says a cancel before the creator accepts is free', async () => {
    serve({ ...base, stage: 'BEFORE_ACCEPTANCE', outcome: 'NO_CHARGE', warnsCanceller: false })
    renderPanel('brand')

    expect(await screen.findByText(/cancel for free. Nothing is charged/)).toBeInTheDocument()
    expect(screen.queryByText(/warning is added/)).not.toBeInTheDocument()
  })

  it('says nothing is charged while the brand has not paid, and still warns', async () => {
    serve({ ...base, outcome: 'NO_CHARGE' })
    renderPanel('brand')

    expect(
      await screen.findByText(/has not paid yet. If you cancel now, nothing is charged/),
    ).toBeInTheDocument()
    expect(screen.getByText(/warning is added/)).toBeInTheDocument()
  })

  it('says that cancelling after work started opens a dispute, and the button says so (EEC-54)', async () => {
    const user = userEvent.setup()
    serve(
      {
        ...base,
        stage: 'WORK_STARTED',
        outcome: 'DISPUTE_OPENED',
        warnsCanceller: false,
        blockedReason: 'Work on this campaign has started, so cancelling it opens a dispute.',
      },
      {
        campaignId: 42,
        status: 'DISPUTED',
        stage: 'WORK_STARTED',
        outcome: 'DISPUTE_OPENED',
        warningIssued: false,
        refundPending: false,
        cancellationId: 9,
      },
    )
    const onChanged = renderPanel('creator')

    expect(
      await screen.findByText(/It opens a dispute: the payment stays frozen/),
    ).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Cancel and open a dispute' })).toBeInTheDocument()
    expect(screen.queryByText(/warning is added/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /cancel campaign/i })).not.toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Open a dispute' }))
    await user.click(await screen.findByRole('button', { name: 'Yes, open the dispute' }))

    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    expect(apiFetchMock).toHaveBeenCalledWith(
      '/api/creator/campaigns/42/cancel',
      expect.objectContaining({ method: 'POST' }),
    )
  })

  it('shows why a campaign whose payment release is authorized cannot be cancelled', async () => {
    serve({
      ...base,
      canCancel: false,
      stage: null,
      outcome: null,
      warnsCanceller: false,
      blockedReason:
        'The payment for this campaign is already authorized for release, so it can no longer be cancelled.',
    })
    renderPanel('brand')

    expect(await screen.findByText(/already authorized for release/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /cancel campaign/i })).not.toBeInTheDocument()
  })
})

describe('cancelling', () => {
  it('asks to confirm, then cancels with an idempotency key and asks the page to reload', async () => {
    const user = userEvent.setup()
    serve(base, {
      campaignId: 42,
      status: 'CANCELLED',
      stage: 'BEFORE_WORK',
      outcome: 'FULL_REFUND',
    })
    const onChanged = renderPanel('brand')

    await user.click(await screen.findByRole('button', { name: 'Cancel campaign' }))
    expect(apiFetchMock).not.toHaveBeenCalledWith(
      '/api/brand/campaigns/42/cancel',
      expect.anything(),
    )
    await user.click(screen.getByRole('button', { name: 'Yes, cancel the campaign' }))

    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    const call = apiFetchMock.mock.calls.find(([path]) => path === '/api/brand/campaigns/42/cancel')
    expect(call?.[1]).toMatchObject({ method: 'POST' })
    const init = (call ?? [])[1] as { headers: Record<string, string> }
    expect(init.headers['Idempotency-Key']).toMatch(/.+/)
  })

  it('can be backed out of without a request', async () => {
    const user = userEvent.setup()
    serve(base)
    renderPanel('brand')

    await user.click(await screen.findByRole('button', { name: 'Cancel campaign' }))
    await user.click(screen.getByRole('button', { name: 'Keep the campaign' }))

    expect(screen.getByRole('button', { name: 'Cancel campaign' })).toBeInTheDocument()
    expect(
      apiFetchMock.mock.calls.filter(
        ([, init]) => (init as { method?: string })?.method === 'POST',
      ),
    ).toHaveLength(0)
  })

  it('shows the server refusal (409) and keeps the page honest by reloading', async () => {
    const user = userEvent.setup()
    apiFetchMock.mockImplementation((_path: string, init?: { method?: string }) =>
      init?.method === 'POST'
        ? Promise.reject(new ApiError(409, { detail: 'Work on this campaign has started.' }))
        : (Promise.resolve(base) as never),
    )
    const onChanged = renderPanel('creator')

    await user.click(await screen.findByRole('button', { name: 'Cancel campaign' }))
    await user.click(screen.getByRole('button', { name: 'Yes, cancel the campaign' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Work on this campaign has started.')
    expect(onChanged).toHaveBeenCalled()
  })
})

describe('no proof by the last posting date (FR-F9.4)', () => {
  const late: CancellationOptions = {
    ...base,
    stage: 'NO_PROOF_BY_DEADLINE',
    warnsCanceller: false,
    canExtendPosting: true,
  }

  it('offers the brand the one extension next to the full-refund cancel', async () => {
    const user = userEvent.setup()
    serve(late, { campaignId: 42, lastPostingDate: '2030-02-05', postingExtensionUsed: true })
    const onChanged = renderPanel('brand')

    expect(await screen.findByText(/No proof arrived by the last posting date/)).toBeInTheDocument()
    expect(screen.getByText(/You can do this once/)).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Extend posting date' }))

    await waitFor(() => expect(onChanged).toHaveBeenCalled())
    const call = apiFetchMock.mock.calls.find(
      ([path]) => path === '/api/brand/campaigns/42/posting-extension',
    )
    const init = (call ?? [])[1] as { body: { lastPostingDate: string } }
    expect(init.body.lastPostingDate).toMatch(/^\d{4}-\d{2}-\d{2}$/)
  })

  it('does not offer the extension again once it was used, and says so', async () => {
    serve({ ...late, canExtendPosting: false, postingExtensionUsed: true })
    renderPanel('brand')

    expect(await screen.findByText(/already extended once/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Extend posting date' })).not.toBeInTheDocument()
  })

  it('never offers the extension to the creator', async () => {
    serve({
      ...late,
      stage: 'WORK_STARTED',
      canCancel: true,
      outcome: 'DISPUTE_OPENED',
      blockedReason: 'Dispute.',
    })
    renderPanel('creator')

    await screen.findByText(/It opens a dispute/)
    expect(screen.queryByRole('button', { name: 'Extend posting date' })).not.toBeInTheDocument()
  })

  it('shows the server message when the date is refused', async () => {
    const user = userEvent.setup()
    apiFetchMock.mockImplementation((_path: string, init?: { method?: string }) =>
      init?.method === 'POST'
        ? Promise.reject(
            new ApiError(400, { errors: { lastPostingDate: 'Choose a date after today.' } }),
          )
        : (Promise.resolve(late) as never),
    )
    renderPanel('brand')

    await user.click(await screen.findByRole('button', { name: 'Extend posting date' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('Choose a date after today.')
  })
})

describe('after the cancellation (FR-F9.5)', () => {
  const cancelled = (who: 'BRAND' | 'CREATOR', refunded: boolean): CancellationOptions => ({
    ...base,
    canCancel: false,
    stage: null,
    outcome: null,
    warnsCanceller: false,
    cancellation: {
      cancelledBy: who,
      stage: 'BEFORE_WORK',
      outcome: 'FULL_REFUND',
      cancelledAt: '2030-01-03T10:00:00Z',
      refunded,
    },
  })

  it('tells the brand its own cancel is being refunded, then refunded', async () => {
    serve(cancelled('BRAND', false))
    renderPanel('brand')
    expect(
      await screen.findByText(/You cancelled this campaign. The payment is being refunded/),
    ).toBeInTheDocument()
  })

  it('tells the brand the creator cancelled and the money is back', async () => {
    serve(cancelled('CREATOR', true))
    renderPanel('brand')
    expect(
      await screen.findByText(
        /The creator cancelled this campaign. The payment was refunded to the brand in full/,
      ),
    ).toBeInTheDocument()
  })

  it('tells the creator the brand cancelled', async () => {
    serve({
      ...cancelled('BRAND', false),
      cancellation: { ...cancelled('BRAND', false).cancellation!, outcome: 'NO_CHARGE' },
    })
    renderPanel('creator')
    expect(
      await screen.findByText(/The brand cancelled this campaign. Nothing was charged/),
    ).toBeInTheDocument()
  })

  it('says why when the brand cancelled for want of proof', async () => {
    const c = cancelled('BRAND', true)
    serve({ ...c, cancellation: { ...c.cancellation!, stage: 'NO_PROOF_BY_DEADLINE' } })
    renderPanel('creator')
    expect(
      await screen.findByText(/because no proof arrived by the last posting date/),
    ).toBeInTheDocument()
  })
})

it('stays empty when the server answers something unexpected', async () => {
  apiFetchMock.mockResolvedValue({ id: 42, name: 'a campaign, not options' } as never)
  const { container } = render(
    <CancelCampaignPanel campaignId={42} viewer="brand" refreshKey="x" onChanged={vi.fn()} />,
  )
  await waitFor(() => expect(apiFetchMock).toHaveBeenCalled())
  expect(container).toBeEmptyDOMElement()
})

describe('where the panel shows', () => {
  it('shows for the stages the rules cover, per role', () => {
    expect(showsCancellation('brand', 'AWAITING_CREATOR_RESPONSE')).toBe(true)
    expect(showsCancellation('creator', 'AWAITING_CREATOR_RESPONSE')).toBe(false)
    for (const status of ['AWAITING_PAYMENT', 'ACTIVE', 'PROOF_SUBMITTED', 'CANCELLED'] as const) {
      expect(showsCancellation('brand', status)).toBe(true)
      expect(showsCancellation('creator', status)).toBe(true)
    }
    expect(showsCancellation('brand', 'COMPLETED')).toBe(false)
    expect(showsCancellation('brand', 'REMOVED')).toBe(false)
  })
})
