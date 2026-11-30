import { useCallback, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import { isClaimToken } from '../api/claims'
import { ApiError } from '../api/client'
import { checkScanCode, scanRedemption, type RedemptionConfirmation } from '../api/redemptions'
import { useMe } from '../auth/useMe'
import { useFetch } from '../layout/useFetch'
import { formatUSD } from '../lib/money'
import { parseUSDToCents } from '../lib/moneyInput'
import { RedemptionCamera } from './RedemptionCamera'
import './redemptionScan.css'

interface Branch {
  id: number
  name: string
  location: string
}

export function RedemptionScanPage() {
  const { state } = useMe()
  return (
    <main className="fl-page fl-stack redemption-scan">
      <header className="fl-pagehead">
        <h1>Scan a diner’s QR code</h1>
      </header>
      {state.status === 'authenticated' && (
        <ScanForm key={state.me.id} storageKey={`flavors.redemption.branch.${state.me.id}`} />
      )}
    </main>
  )
}

function ScanForm({ storageKey }: { storageKey: string }) {
  const branches = useFetch<Branch[]>('/api/brand/branches')
  const [savedBranch, setSavedBranch] = useState(() => {
    try {
      return localStorage.getItem(storageKey) ?? ''
    } catch {
      return ''
    }
  })
  const [token, setToken] = useState('')
  const [bill, setBill] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const [camera, setCamera] = useState(false)
  const [cameraError, setCameraError] = useState('')
  const [error, setError] = useState('')
  const [confirmation, setConfirmation] = useState<RedemptionConfirmation | null>(null)
  const [busy, setBusy] = useState(false)
  const submitting = useRef(false)
  const selectedBranch =
    branches.status === 'ready'
      ? branches.data.find((branch) => String(branch.id) === savedBranch)
      : undefined

  const branchId = selectedBranch?.id
  const acceptScan = useCallback(
    async (value: string | null) => {
      if (branchId === undefined || submitting.current) return
      submitting.current = true
      setBusy(true)
      setToken('')
      setCamera(false)
      setConfirmed(false)
      setError('')
      try {
        await checkScanCode(branchId, value)
        setToken(value ?? '')
      } catch (error) {
        setError(
          error instanceof ApiError ? error.message : 'Could not check the QR code. Try again.',
        )
      } finally {
        submitting.current = false
        setBusy(false)
      }
    },
    [branchId],
  )

  const cameraFailed = useCallback((message: string) => {
    setToken('')
    setConfirmed(false)
    setCameraError(message)
    setCamera(false)
  }, [])

  function selectBranch(value: string) {
    setSavedBranch(value)
    setConfirmed(false)
    setCamera(false)
    setCameraError('')
    setError('')
    try {
      localStorage.setItem(storageKey, value)
    } catch {
      // The branch can still be used for this visit.
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (submitting.current || confirmation || camera) return
    setError('')
    if (!selectedBranch) return setError('Select this device’s branch.')
    const qrToken = token.trim()
    if (!qrToken) return setError('Scan or enter a valid diner QR code.')
    if (!isClaimToken(qrToken)) return acceptScan(null)
    const cents = parseUSDToCents(bill)
    if (cents === null || cents <= 0)
      return setError('Enter a positive USD bill with at most two decimal places.')
    if (!confirmed) return setError('Confirm that the diner paid and received the discount.')

    submitting.current = true
    setBusy(true)
    setCamera(false)
    try {
      setConfirmation(await scanRedemption(selectedBranch.id, qrToken, cents))
      setToken('')
      setBill('')
      setConfirmed(false)
    } catch (error) {
      submitting.current = false
      if (error instanceof ApiError && error.problem.reason === 'INVALID_TOKEN') {
        setToken('')
        setConfirmed(false)
      }
      setError(
        error instanceof ApiError ? error.message : 'Could not register the redemption. Try again.',
      )
    } finally {
      setBusy(false)
    }
  }

  if (branches.status === 'loading') return <p aria-busy="true">Loading branches…</p>
  if (branches.status === 'error')
    return <p role="alert">Could not load branches. Refresh to try again.</p>
  if (branches.data.length === 0) {
    return (
      <p>
        Add a branch in your <Link to="/brand/account">brand account</Link> to scan diner codes.
      </p>
    )
  }

  return (
    <>
      <div className="fl-card fl-field">
        <label className="fl-label" htmlFor="scan-branch">
          Branch on this device
        </label>
        <select
          id="scan-branch"
          className="fl-select"
          value={selectedBranch?.id ?? ''}
          onChange={(event) => selectBranch(event.target.value)}
          disabled={busy}
        >
          <option value="">Select a branch</option>
          {branches.data.map((branch) => (
            <option value={branch.id} key={branch.id}>
              {branch.name} · {branch.location}
            </option>
          ))}
        </select>
      </div>
      {confirmation ? (
        <section className="fl-card fl-stack">
          <h2 role="status">Redemption registered</h2>
          <dl className="fl-kv">
            <dt>Bill before discount</dt>
            <dd>{formatUSD(confirmation.billCents)}</dd>
            <dt>Discount ({confirmation.discountPercent}%)</dt>
            <dd>{formatUSD(confirmation.discountCents)}</dd>
            <dt>Final amount</dt>
            <dd>{formatUSD(confirmation.finalCents)}</dd>
          </dl>
          <button
            className="fl-btn fl-btn--primary"
            onClick={() => {
              submitting.current = false
              setConfirmation(null)
            }}
          >
            Scan another code
          </button>
        </section>
      ) : (
        selectedBranch && (
          <form className="fl-card fl-stack" onSubmit={submit} aria-busy={busy}>
            <button
              className="fl-btn fl-btn--outline"
              type="button"
              disabled={busy}
              onClick={() => {
                setCameraError('')
                setError('')
                setToken('')
                setConfirmed(false)
                setCamera(!camera)
              }}
            >
              {camera ? 'Stop camera' : 'Scan with camera'}
            </button>
            {camera && <RedemptionCamera onScan={acceptScan} onError={cameraFailed} />}
            {cameraError && <p role="status">{cameraError}</p>}
            <div className="fl-field">
              <label className="fl-label" htmlFor="scan-token">
                QR token
              </label>
              <input
                id="scan-token"
                className="fl-input"
                disabled={busy || camera}
                autoComplete="off"
                autoCapitalize="none"
                spellCheck={false}
                value={token}
                onChange={(event) => {
                  setToken(event.target.value)
                  setConfirmed(false)
                }}
              />
            </div>
            <div className="fl-field">
              <label className="fl-label" htmlFor="scan-bill">
                Bill before discount (USD)
              </label>
              <input
                id="scan-bill"
                className="fl-input"
                inputMode="decimal"
                disabled={busy || camera}
                value={bill}
                onChange={(event) => {
                  setBill(event.target.value)
                  setConfirmed(false)
                }}
              />
            </div>
            <label className="fl-check">
              <input
                type="checkbox"
                checked={confirmed}
                disabled={busy || camera}
                onChange={(event) => setConfirmed(event.target.checked)}
              />
              <span className="fl-check__box" aria-hidden="true" />
              <span>The diner has paid and received the discount.</span>
            </label>
            {error && (
              <p className="fl-alert fl-alert--danger" role="alert">
                {error}
              </p>
            )}
            <button className="fl-btn fl-btn--primary" disabled={busy || camera} type="submit">
              {busy ? 'Registering…' : 'Register redemption'}
            </button>
          </form>
        )
      )}
    </>
  )
}
