import { useMemo, useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import {
  listAdminUsers,
  suspendUser,
  type AccountStatus,
  type AdminUser,
  type AdminUserParams,
} from '../api/adminUsers'
import { ApiError } from '../api/client'
import type { Role } from '../auth/authContext'
import { Icon } from '../layout/Icon'
import { Pager } from '../layout/Pager'
import { useDebounced } from '../lib/useDebounced'
import { useSearchResults } from '../lib/useSearchResults'

const PAGE_SIZE = 20

const roleLabels: Record<Role, string> = { ADMIN: 'Admin', BRAND: 'Brand', CREATOR: 'Creator' }
const statusLabels: Record<AccountStatus, string> = {
  ACTIVE: 'Active',
  SUSPENDED: 'Suspended',
  PENDING_PROFILE: 'Registration incomplete',
}
const statusChips: Record<AccountStatus, string> = {
  ACTIVE: 'fl-chip--success',
  SUSPENDED: 'fl-chip--danger',
  PENDING_PROFILE: 'fl-chip--neutral',
}

interface Form {
  q: string
  role: Role | ''
  status: AccountStatus | ''
  page: number
}
const emptyForm: Form = { q: '', role: '', status: '', page: 0 }

/** `reload` only makes a new params object, so the list loads again after a suspension. */
type Params = AdminUserParams & { reload: number }

function messageOf(error: unknown): string {
  if (error instanceof ApiError) return error.problem.errors?.reason ?? error.message
  return 'Could not reach the server. Please try again.'
}

function canSuspend(account: AdminUser) {
  return account.status === 'ACTIVE' && account.role !== 'ADMIN'
}

/** FR-F21.1, FR-F21.2: every account with its role and status; an active creator or brand can be suspended. */
export function AdminUsersPage() {
  const [form, setForm] = useState<Form>(emptyForm)
  const [reload, setReload] = useState(0)
  const [selected, setSelected] = useState<AdminUser | null>(null)
  const [reason, setReason] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [message, setMessage] = useState<string | null>(null)

  const debounced = useDebounced(form)
  const params = useMemo<Params>(
    () => ({ ...debounced, q: debounced.q.trim(), size: PAGE_SIZE, reload }),
    [debounced, reload],
  )
  const results = useSearchResults(params, listAdminUsers)

  // A new search goes back to page one; only the pager changes `page` alone.
  function change(patch: Partial<Form>) {
    setForm((current) => ({ ...current, ...patch, page: 0 }))
  }

  function choose(account: AdminUser) {
    setSelected(account)
    setReason('')
    setError(null)
    setMessage(null)
  }

  async function suspend(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy || !selected || !reason.trim()) return
    setBusy(true)
    setError(null)
    try {
      const updated = await suspendUser(selected.id, reason.trim())
      setSelected(null)
      setReason('')
      setMessage(`${updated.email} has been suspended.`)
    } catch (e) {
      setError(messageOf(e))
      // 409: someone else suspended it after the list loaded. Close the form; the reload shows the new status.
      if (e instanceof ApiError && e.status === 409) setSelected(null)
    } finally {
      setBusy(false)
      setReload((current) => current + 1)
    }
  }

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <div>
          <h1>Manage users</h1>
          <p>
            Every account with its role and status. Suspend a creator or brand that breaks the
            rules.
          </p>
        </div>
        <Link className="fl-btn fl-btn--outline" to="/admin">
          Back to admin console
        </Link>
      </header>

      <div className="fl-card fl-section fl-row">
        <div className="fl-field">
          <label className="fl-label" htmlFor="user-search">
            Search by email
          </label>
          <input
            className="fl-input"
            id="user-search"
            type="search"
            maxLength={254}
            value={form.q}
            onChange={(event) => change({ q: event.target.value })}
          />
        </div>
        <div className="fl-field">
          <label className="fl-label" htmlFor="user-role">
            Role
          </label>
          <select
            className="fl-select"
            id="user-role"
            value={form.role}
            onChange={(event) => change({ role: event.target.value as Form['role'] })}
          >
            <option value="">All roles</option>
            <option value="CREATOR">Creator</option>
            <option value="BRAND">Brand</option>
            <option value="ADMIN">Admin</option>
          </select>
        </div>
        <div className="fl-field">
          <label className="fl-label" htmlFor="user-status">
            Status
          </label>
          <select
            className="fl-select"
            id="user-status"
            value={form.status}
            onChange={(event) => change({ status: event.target.value as Form['status'] })}
          >
            <option value="">All statuses</option>
            <option value="ACTIVE">Active</option>
            <option value="SUSPENDED">Suspended</option>
            <option value="PENDING_PROFILE">Registration incomplete</option>
          </select>
        </div>
      </div>

      {error && (
        <div className="fl-alert fl-alert--danger" role="alert">
          {error}
        </div>
      )}
      {message && (
        <div className="fl-alert fl-alert--success" role="status">
          {message}
        </div>
      )}

      {selected && (
        <form
          className="fl-card fl-section fl-stack"
          aria-label="Suspend account"
          onSubmit={suspend}
        >
          <h2 className="fl-card__title">Suspend {selected.email}</h2>
          <p>Suspension ends all active sessions and blocks sign-in.</p>
          <div className="fl-field">
            <label className="fl-label" htmlFor="suspension-reason">
              Suspension reason
            </label>
            <textarea
              className="fl-textarea"
              id="suspension-reason"
              value={reason}
              onChange={(event) => setReason(event.target.value)}
              maxLength={1000}
              required
              disabled={busy}
            />
          </div>
          <div className="fl-actions">
            <button
              className="fl-btn fl-btn--outline"
              type="button"
              disabled={busy}
              onClick={() => setSelected(null)}
            >
              Cancel
            </button>
            <button
              className="fl-btn fl-btn--danger"
              type="submit"
              disabled={busy || !reason.trim()}
            >
              Suspend account
            </button>
          </div>
        </form>
      )}

      {results.status === 'error' && (
        <div className="fl-alert fl-alert--danger" role="alert">
          <Icon name="alert" />
          <div>Could not load the accounts. Please try again.</div>
        </div>
      )}
      {results.status === 'loading' && (
        <div className="fl-card" aria-busy="true" aria-label="Loading accounts">
          <div className="fl-skel fl-skel--line" />
        </div>
      )}
      {results.status === 'ready' && results.data.items.length === 0 && (
        <p className="fl-card fl-section">No accounts match these filters.</p>
      )}
      {results.status === 'ready' && results.data.items.length > 0 && (
        <>
          <div className="fl-card fl-section fl-tablewrap">
            <table className="fl-table" aria-label="Accounts">
              <thead>
                <tr>
                  <th>Email</th>
                  <th>Role</th>
                  <th>Status</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {results.data.items.map((account) => (
                  <tr key={account.id}>
                    <td>{account.email}</td>
                    <td>{roleLabels[account.role]}</td>
                    <td>
                      <span className={`fl-chip ${statusChips[account.status]}`}>
                        {statusLabels[account.status]}
                      </span>
                    </td>
                    <td>
                      {canSuspend(account) && (
                        <button
                          className="fl-btn fl-btn--outline fl-btn--sm"
                          type="button"
                          aria-label={`Suspend ${account.email}`}
                          disabled={busy}
                          onClick={() => choose(account)}
                        >
                          Suspend
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pager
            page={results.data.page}
            size={results.data.size}
            total={results.data.totalItems}
            onPage={(page) => setForm((current) => ({ ...current, page }))}
          />
        </>
      )}
    </div>
  )
}
