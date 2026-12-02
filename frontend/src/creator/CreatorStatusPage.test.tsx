import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import { CreatorStatusPage } from './CreatorStatusPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)

function answers(warnings: unknown) {
  apiFetchMock.mockImplementation((path: string) =>
    Promise.resolve(
      path === '/api/creator/warnings'
        ? warnings
        : { verificationStatus: 'APPROVED', rejectionReason: null },
    ),
  )
}

const renderPage = () =>
  render(
    <MemoryRouter>
      <CreatorStatusPage />
    </MemoryRouter>,
  )

beforeEach(() => apiFetchMock.mockReset())

// F5 / FR-F9.2: the warning the cancel screen promised ("a warning will be added to your profile") is on the profile.
it("shows the warnings recorded on the creator's profile", async () => {
  answers([
    {
      campaignId: 18,
      reason: 'Cancelled campaign QA C5 after it was accepted (BEFORE_START).',
      createdAt: '2026-12-01T10:00:00Z',
    },
  ])
  renderPage()

  const box = await screen.findByRole('region', { name: 'Warnings on your profile' })
  expect(box).toHaveTextContent('Cancelled campaign QA C5 after it was accepted')
})

it('shows no warnings box when there are none, and still works when they cannot be loaded', async () => {
  answers([])
  const view = renderPage()
  expect(await screen.findByText('Your profile is verified.', { exact: false })).toBeInTheDocument()
  expect(screen.queryByRole('region', { name: /Warnings/ })).not.toBeInTheDocument()
  view.unmount()

  apiFetchMock.mockImplementation((path: string) =>
    path === '/api/creator/warnings'
      ? Promise.reject(new Error('down'))
      : Promise.resolve({ verificationStatus: 'APPROVED', rejectionReason: null }),
  )
  renderPage()
  expect(await screen.findByText('Your profile is verified.', { exact: false })).toBeInTheDocument()
})
