import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import type { AppNotification } from '../api/notifications'
import { campaignPath, NotificationBell } from './NotificationBell'

// The server decides what the bell shows; the tests fake its answers.
vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

const accepted: AppNotification = {
  id: 5,
  campaignId: 7,
  type: 'CAMPAIGN_ACCEPTED',
  message: 'Lara accepted your request for campaign Burger Launch.',
  read: false,
  createdAt: '2026-12-01T09:00:00Z',
}
const released: AppNotification = {
  id: 6,
  campaignId: 7,
  type: 'PAYMENT_RELEASED',
  message: 'Your payment for campaign Burger Launch was released.',
  read: true,
  createdAt: '2026-11-30T09:00:00Z',
}

function serverWith(list: AppNotification[]) {
  const unread = list.filter((n) => !n.read).length
  apiFetchMock.mockImplementation((path: string) => {
    if (path === '/api/notifications/unread-count') return Promise.resolve({ count: unread })
    if (path === '/api/notifications') return Promise.resolve(list)
    return Promise.resolve(undefined)
  })
}

function Where() {
  const { pathname } = useLocation()
  return <p data-testid="where">{pathname}</p>
}

function renderBell(role: 'CREATOR' | 'BRAND' = 'CREATOR') {
  return render(
    <MemoryRouter initialEntries={['/start']}>
      <Routes>
        <Route
          path="*"
          element={
            <>
              <NotificationBell role={role} />
              <Where />
            </>
          }
        />
      </Routes>
    </MemoryRouter>,
  )
}

beforeEach(() => {
  apiFetchMock.mockReset()
})

describe('the notification bell', () => {
  it.each(['CREATOR_APPROVED', 'CREATOR_REJECTED'])('opens profile status for %s', async (type) => {
    const user = userEvent.setup()
    const message = 'Your creator profile was reviewed.'
    serverWith([{ ...accepted, campaignId: null, type, message }])
    renderBell()
    await user.click(await screen.findByRole('button', { name: /^Notifications/ }))
    await user.click(await screen.findByText(message))
    expect(screen.getByTestId('where')).toHaveTextContent('/creator/status')
    expect(apiFetchMock).toHaveBeenCalledWith('/api/notifications/5/read', { method: 'POST' })
  })

  it('shows how many notifications are unread', async () => {
    serverWith([accepted, released])
    renderBell()

    expect(
      await screen.findByRole('button', { name: 'Notifications, 1 unread' }),
    ).toBeInTheDocument()
  })

  it('lists the notifications when it is opened', async () => {
    const user = userEvent.setup()
    serverWith([accepted, released])
    renderBell()

    await user.click(await screen.findByRole('button', { name: /^Notifications/ }))

    expect(await screen.findByText(accepted.message)).toBeInTheDocument()
    expect(screen.getByText(released.message)).toBeInTheDocument()
  })

  it('opens the campaign from a notification and marks it as read', async () => {
    const user = userEvent.setup()
    serverWith([accepted])
    renderBell()
    await user.click(await screen.findByRole('button', { name: /^Notifications/ }))

    await user.click(await screen.findByText(accepted.message))

    expect(screen.getByTestId('where')).toHaveTextContent('/creator/campaigns/7')
    expect(apiFetchMock).toHaveBeenCalledWith('/api/notifications/5/read', { method: 'POST' })
  })

  // C4 / EEC-59 FR-F18.3: a real link, so it can be opened in a new tab and read out as a link.
  it('makes a notification with a campaign a link to that campaign, and one without a plain button', async () => {
    const user = userEvent.setup()
    serverWith([
      accepted,
      { ...released, id: 9, campaignId: null, type: 'OTHER', message: 'Hello.' },
    ])
    renderBell()
    await user.click(await screen.findByRole('button', { name: /^Notifications/ }))

    expect(await screen.findByRole('link', { name: /Lara accepted/ })).toHaveAttribute(
      'href',
      '/creator/campaigns/7',
    )
    expect(screen.queryByRole('link', { name: /Hello/ })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: /Hello/ })).toBeInTheDocument()
  })

  it('opens the campaign inside the brand area for a brand', async () => {
    const user = userEvent.setup()
    serverWith([accepted])
    renderBell('BRAND')
    await user.click(await screen.findByRole('button', { name: /^Notifications/ }))

    await user.click(await screen.findByText(accepted.message))

    expect(screen.getByTestId('where')).toHaveTextContent('/brand/campaigns/7')
  })

  it('counts a read notification down without leaving the page when it has no campaign', async () => {
    const user = userEvent.setup()
    serverWith([{ ...accepted, campaignId: null }])
    renderBell()
    await user.click(await screen.findByRole('button', { name: 'Notifications, 1 unread' }))

    await user.click(await screen.findByText(accepted.message))

    expect(await screen.findByRole('button', { name: 'Notifications' })).toBeInTheDocument()
    expect(screen.getByTestId('where')).toHaveTextContent('/start')
  })

  it('marks everything as read', async () => {
    const user = userEvent.setup()
    serverWith([accepted, released])
    renderBell()
    await user.click(await screen.findByRole('button', { name: /^Notifications/ }))

    await user.click(await screen.findByRole('button', { name: 'Mark all as read' }))

    expect(apiFetchMock).toHaveBeenCalledWith('/api/notifications/read-all', { method: 'POST' })
    expect(await screen.findByRole('button', { name: 'Notifications' })).toBeInTheDocument()
  })

  it('says so when there is nothing yet', async () => {
    const user = userEvent.setup()
    serverWith([])
    renderBell()

    await user.click(await screen.findByRole('button', { name: 'Notifications' }))

    expect(await screen.findByText('No notifications yet.')).toBeInTheDocument()
  })

  it('shows no number and an error message when the server cannot answer', async () => {
    const user = userEvent.setup()
    apiFetchMock.mockRejectedValue(new Error('down'))
    renderBell()

    await user.click(await screen.findByRole('button', { name: 'Notifications' }))

    expect(await screen.findByText('Could not load notifications.')).toBeInTheDocument()
  })

  it('builds the campaign address of each area', () => {
    expect(campaignPath('BRAND', 7)).toBe('/brand/campaigns/7')
    expect(campaignPath('CREATOR', 7)).toBe('/creator/campaigns/7')
  })
})
