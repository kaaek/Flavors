import { render, screen, waitFor, within } from '@testing-library/react'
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

const lara = { id: 7, email: 'lara@example.com', role: 'CREATOR', status: 'ACTIVE' }
const firstPage = '/api/admin/users?page=0&size=20'

function page(items: object[], total = items.length, pageNumber = 0) {
  return { items, page: pageNumber, size: 20, totalItems: total }
}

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

function row(email: string) {
  return screen.getByRole('cell', { name: email }).closest('tr') as HTMLElement
}

it('lists the accounts with role and status and suspends one with a reason', async () => {
  const user = userEvent.setup()
  let suspended = false
  apiFetchMock.mockImplementation(async (path) => {
    if (path === '/api/me') return { id: 1, email: 'admin@example.com', role: 'ADMIN' }
    if (path === firstPage) {
      return page([
        { id: 1, email: 'admin@example.com', role: 'ADMIN', status: 'ACTIVE' },
        { id: 9, email: 'brand@example.com', role: 'BRAND', status: 'ACTIVE' },
        { ...lara, status: suspended ? 'SUSPENDED' : 'ACTIVE' },
      ])
    }
    if (path === '/api/admin/users/7/suspend') {
      suspended = true
      return { ...lara, status: 'SUSPENDED' }
    }
    return []
  })
  renderApp('/admin')

  await user.click(await screen.findByRole('link', { name: 'Manage users' }))
  expect(screen.getByRole('heading', { name: 'Manage users' })).toBeInTheDocument()
  expect(await screen.findByRole('cell', { name: lara.email })).toBeInTheDocument()
  expect(within(row(lara.email)).getByText('Creator')).toBeInTheDocument()
  expect(within(row(lara.email)).getByText('Active')).toBeInTheDocument()
  expect(within(row('brand@example.com')).getByText('Brand')).toBeInTheDocument()
  // An admin, here the one logged in, can't be suspended.
  expect(within(row('admin@example.com')).queryByRole('button')).not.toBeInTheDocument()

  await user.click(screen.getByRole('button', { name: `Suspend ${lara.email}` }))
  const form = screen.getByRole('form', { name: 'Suspend account' })
  const submit = within(form).getByRole('button', { name: 'Suspend account' })
  const reason = within(form).getByRole('textbox', { name: 'Suspension reason' })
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
  expect(screen.queryByRole('form', { name: 'Suspend account' })).not.toBeInTheDocument()
  // The list loads again and shows the new status.
  await waitFor(() => expect(within(row(lara.email)).getByText('Suspended')).toBeInTheDocument())
  expect(within(row(lara.email)).queryByRole('button')).not.toBeInTheDocument()
})

it('keeps a creator out of the admin route', async () => {
  apiFetchMock.mockResolvedValue(lara)
  renderApp('/admin/users')

  expect(await screen.findByRole('heading', { name: 'Not allowed' })).toBeInTheDocument()
  expect(screen.queryByRole('table', { name: 'Accounts' })).not.toBeInTheDocument()
})

it('searches by email and filters by role and status, back on page one', async () => {
  const user = userEvent.setup()
  apiFetchMock.mockResolvedValue(page([lara], 45))
  renderPage()

  await screen.findByRole('cell', { name: lara.email })
  await user.click(screen.getByRole('button', { name: 'Next' }))
  await waitFor(() =>
    expect(apiFetchMock).toHaveBeenLastCalledWith('/api/admin/users?page=1&size=20'),
  )

  await user.type(screen.getByRole('searchbox', { name: 'Search by email' }), ' lara ')
  await user.selectOptions(screen.getByRole('combobox', { name: 'Role' }), 'CREATOR')
  await user.selectOptions(screen.getByRole('combobox', { name: 'Status' }), 'SUSPENDED')

  await waitFor(() =>
    expect(apiFetchMock).toHaveBeenLastCalledWith(
      '/api/admin/users?q=lara&role=CREATOR&status=SUSPENDED&page=0&size=20',
    ),
  )
})

it.each([
  [{ role: 'ADMIN' }, 'Admin'],
  [{ status: 'SUSPENDED' }, 'Suspended'],
  [{ status: 'PENDING_PROFILE' }, 'Registration incomplete'],
])('offers no suspension for an account that is %j', async (overrides, label) => {
  apiFetchMock.mockResolvedValue(page([{ ...lara, ...overrides }]))
  renderPage()

  expect(await screen.findByText(label, { selector: '.fl-chip, td' })).toBeInTheDocument()
  expect(within(row(lara.email)).queryByRole('button')).not.toBeInTheDocument()
})

it('says so when no account matches', async () => {
  apiFetchMock.mockResolvedValueOnce(page([]))
  renderPage()
  expect(await screen.findByText('No accounts match these filters.')).toBeInTheDocument()
})

it('shows an error when the list cannot load', async () => {
  apiFetchMock.mockRejectedValue(new TypeError('offline'))
  renderPage()
  expect(await screen.findByRole('alert')).toHaveTextContent('Could not load the accounts.')
})

it('shows the conflict when another admin suspended the account first, and reloads the list', async () => {
  const user = userEvent.setup()
  let calls = 0
  apiFetchMock.mockImplementation(async (path) => {
    if (path === '/api/admin/users/7/suspend') {
      throw new ApiError(409, { detail: 'This account is already suspended.' })
    }
    calls += 1
    return page([{ ...lara, status: calls > 1 ? 'SUSPENDED' : 'ACTIVE' }])
  })
  renderPage()

  await user.click(await screen.findByRole('button', { name: `Suspend ${lara.email}` }))
  await user.type(screen.getByRole('textbox', { name: 'Suspension reason' }), 'Policy')
  await user.click(screen.getByRole('button', { name: 'Suspend account' }))

  expect(await screen.findByRole('alert')).toHaveTextContent('This account is already suspended.')
  expect(screen.queryByRole('form', { name: 'Suspend account' })).not.toBeInTheDocument()
  expect(await screen.findByText('Suspended', { selector: '.fl-chip' })).toBeInTheDocument()
  expect(screen.queryByRole('status')).not.toBeInTheDocument()
})
