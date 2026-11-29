import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { ApiError, apiFetch } from '../api/client'
import { AppRoutes } from '../App'
import { AuthProvider } from '../auth/AuthProvider'
import { AdminUsersPage } from './AdminUsersPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const apiFetchMock = vi.mocked(apiFetch)
const account = { id: 7, email: 'lara@example.com', role: 'CREATOR', status: 'ACTIVE' }
const lookup = '/api/admin/users?email=lara%40example.com'

beforeEach(() => {
  apiFetchMock.mockReset()
})

function renderPage() {
  render(
    <MemoryRouter>
      <AdminUsersPage />
    </MemoryRouter>,
  )
}

function renderApp(path: string) {
  render(
    <MemoryRouter initialEntries={[path]}>
      <AuthProvider>
        <AppRoutes />
      </AuthProvider>
    </MemoryRouter>,
  )
}

async function findAccount(user: ReturnType<typeof userEvent.setup>) {
  await user.type(screen.getByRole('textbox', { name: 'Account email' }), account.email)
  await user.click(screen.getByRole('button', { name: 'Find account' }))
}

it('lets an admin open Manage users from the console and suspend an account with a reason', async () => {
  const user = userEvent.setup()
  apiFetchMock.mockImplementation(async (path) => {
    if (path === '/api/me') return { id: 1, email: 'admin@example.com', role: 'ADMIN' }
    if (path === lookup) return account
    if (path === '/api/admin/users/7/suspend') return { ...account, status: 'SUSPENDED' }
    return []
  })
  renderApp('/admin')

  await user.click(await screen.findByRole('link', { name: 'Manage users' }))
  expect(screen.getByRole('heading', { name: 'Manage users' })).toBeInTheDocument()
  await findAccount(user)

  expect(apiFetchMock).toHaveBeenCalledWith(lookup)
  expect(await screen.findByRole('heading', { name: account.email })).toBeInTheDocument()
  expect(screen.getByText('Creator', { selector: 'dd' })).toBeInTheDocument()
  expect(screen.getByText('Active', { selector: 'dd' })).toBeInTheDocument()
  const submit = screen.getByRole('button', { name: 'Suspend account' })
  const reason = screen.getByRole('textbox', { name: 'Suspension reason' })
  await user.type(reason, '   ')
  expect(submit).toBeDisabled()
  await user.type(reason, 'Repeated policy violations  ')
  await user.click(submit)

  expect(apiFetchMock).toHaveBeenCalledWith('/api/admin/users/7/suspend', {
    method: 'POST',
    body: { reason: 'Repeated policy violations' },
  })
  expect(await screen.findByRole('status')).toHaveTextContent(
    'lara@example.com has been suspended.',
  )
  expect(screen.getByText('Suspended', { selector: 'dd' })).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Suspend account' })).not.toBeInTheDocument()
})

it('keeps a creator out of the admin route', async () => {
  apiFetchMock.mockResolvedValue(account)
  renderApp('/admin/users')

  expect(await screen.findByRole('heading', { name: 'Not allowed' })).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Find account' })).not.toBeInTheDocument()
})

it.each([
  [{ role: 'ADMIN' }, 'Admin'],
  [{ status: 'SUSPENDED' }, 'Suspended'],
  [{ status: 'PENDING_PROFILE' }, 'Registration incomplete'],
])('hides the suspend action if the account is %j', async (overrides, label) => {
  const user = userEvent.setup()
  apiFetchMock.mockResolvedValue({ ...account, ...overrides })
  renderPage()

  await findAccount(user)
  expect(await screen.findByText(label, { selector: 'dd' })).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Suspend account' })).not.toBeInTheDocument()
})

it('shows a clear message when the lookup cannot find the account', async () => {
  const user = userEvent.setup()
  apiFetchMock.mockRejectedValue(new ApiError(404, { detail: 'No account found for that user.' }))
  renderPage()

  await findAccount(user)
  expect(await screen.findByRole('alert')).toHaveTextContent('No account found for that user.')
  expect(screen.queryByRole('region', { name: 'Account details' })).not.toBeInTheDocument()
})

it('shows the conflict when another admin suspended the account after the lookup', async () => {
  const user = userEvent.setup()
  apiFetchMock
    .mockResolvedValueOnce(account)
    .mockRejectedValueOnce(new ApiError(409, { detail: 'This account is already suspended.' }))
  renderPage()

  await findAccount(user)
  await user.type(await screen.findByRole('textbox', { name: 'Suspension reason' }), 'Policy')
  await user.click(screen.getByRole('button', { name: 'Suspend account' }))

  expect(await screen.findByRole('alert')).toHaveTextContent('This account is already suspended.')
  expect(screen.getByText('Suspended', { selector: 'dd' })).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Suspend account' })).not.toBeInTheDocument()
  expect(screen.queryByRole('status')).not.toBeInTheDocument()
})
