import { useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import { ApiError, apiFetch } from '../api/client'
import type { Role } from '../auth/authContext'

type AccountStatus = 'ACTIVE' | 'SUSPENDED' | 'PENDING_PROFILE'

interface AdminUser {
  id: number
  email: string
  role: Role
  status: AccountStatus
}

const roleLabels = { ADMIN: 'Admin', BRAND: 'Brand', CREATOR: 'Creator' }
const statusLabels = {
  ACTIVE: 'Active',
  SUSPENDED: 'Suspended',
  PENDING_PROFILE: 'Registration incomplete',
}

function messageOf(error: unknown): string {
  if (error instanceof ApiError) return error.problem.errors?.reason ?? error.message
  return 'Could not reach the server. Please try again.'
}

export function AdminUsersPage() {
  const [account, setAccount] = useState<AdminUser | null>(null)
  const [reason, setReason] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [message, setMessage] = useState<string | null>(null)

  async function find(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy) return
    const email = String(new FormData(event.currentTarget).get('email') ?? '').trim()
    setBusy(true)
    setAccount(null)
    setReason('')
    setError(null)
    setMessage(null)
    try {
      setAccount(await apiFetch<AdminUser>(`/api/admin/users?${new URLSearchParams({ email })}`))
    } catch (e) {
      setError(messageOf(e))
    } finally {
      setBusy(false)
    }
  }

  async function suspend(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy || account?.status !== 'ACTIVE' || account.role === 'ADMIN' || !reason.trim()) return
    setBusy(true)
    setError(null)
    try {
      const updated = await apiFetch<AdminUser>(`/api/admin/users/${account.id}/suspend`, {
        method: 'POST',
        body: { reason: reason.trim() },
      })
      setAccount(updated)
      setReason('')
      setMessage(`${updated.email} has been suspended.`)
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) {
        setAccount({ ...account, status: 'SUSPENDED' })
      }
      setError(messageOf(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="fl-stack">
      <header className="fl-pagehead">
        <h1>Manage users</h1>
        <Link className="fl-btn fl-btn--outline" to="/admin">
          Back to admin console
        </Link>
      </header>

      <form className="fl-card fl-section fl-stack" onSubmit={find}>
        <div className="fl-field">
          <label className="fl-label" htmlFor="account-email">
            Account email
          </label>
          <input
            className="fl-input"
            id="account-email"
            name="email"
            type="email"
            maxLength={254}
            required
            disabled={busy}
          />
        </div>
        <div className="fl-actions">
          <button className="fl-btn fl-btn--primary" type="submit" disabled={busy}>
            Find account
          </button>
        </div>
      </form>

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

      {account && (
        <section className="fl-card fl-section fl-stack" aria-label="Account details">
          <h2 className="fl-card__title">{account.email}</h2>
          <dl className="fl-kv">
            <dt>Role</dt>
            <dd>{roleLabels[account.role]}</dd>
            <dt>Status</dt>
            <dd>{statusLabels[account.status]}</dd>
          </dl>
          {account.role === 'ADMIN' && <p>Admin accounts cannot be suspended.</p>}
          {account.status === 'ACTIVE' && account.role !== 'ADMIN' && (
            <form className="fl-stack" onSubmit={suspend}>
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
                  className="fl-btn fl-btn--danger"
                  type="submit"
                  disabled={busy || !reason.trim()}
                >
                  Suspend account
                </button>
              </div>
            </form>
          )}
        </section>
      )}
    </div>
  )
}
