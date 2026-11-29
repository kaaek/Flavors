import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '../api/client'
import {
  cancelCampaign,
  extendPostingDate,
  getCancellation,
  type CancellationOptions,
  type Viewer,
} from '../api/cancellation'
import { Icon } from '../layout/Icon'
import { LOCALE } from '../lib/locale'
import { howItWasCancelled, whatCancelDoes } from './messages'

const day = new Intl.DateTimeFormat(LOCALE, { dateStyle: 'medium', timeZone: 'UTC' })
const dateOnly = (iso: string) => day.format(new Date(`${iso}T00:00:00Z`))

interface Props {
  campaignId: number
  viewer: Viewer
  /** Changes whenever the campaign changes, so the panel asks the server again. */
  refreshKey: string
  /** Called after a cancel or an extension, so the page loads the campaign again. */
  onChanged: () => void
}

/** Mounted per campaign and role: a late answer belongs only to its own instance. */
export function CancelCampaignPanel(props: Props) {
  return <Panel key={`${props.viewer}:${props.campaignId}`} {...props} />
}

const isOptions = (value: unknown): value is CancellationOptions =>
  typeof value === 'object' &&
  value !== null &&
  typeof (value as CancellationOptions).canCancel === 'boolean'

/** A week from now, as the default for the one extension (the server allows up to two weeks). */
function inDays(days: number): string {
  const d = new Date()
  d.setDate(d.getDate() + days)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

function Panel({ campaignId, viewer, refreshKey, onChanged }: Props) {
  const [options, setOptions] = useState<CancellationOptions | null>(null)
  const [confirming, setConfirming] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [extendTo, setExtendTo] = useState(() => inDays(7))
  // One key per confirm: if the click is retried, the server answers the same and changes nothing twice.
  const key = useRef<string | null>(null)

  const load = useCallback(() => {
    let cancelled = false
    getCancellation(viewer, campaignId)
      .then((fresh) => {
        if (!cancelled && isOptions(fresh)) setOptions(fresh)
      })
      .catch(() => undefined)
    return () => {
      cancelled = true
    }
  }, [viewer, campaignId])

  // eslint-disable-next-line react-hooks/exhaustive-deps -- refreshKey is the signal to ask again
  useEffect(load, [load, refreshKey])

  if (options === null) return null

  const cancelledText = howItWasCancelled(viewer, options)

  async function confirmCancel() {
    key.current ??= crypto.randomUUID()
    setBusy(true)
    setError(null)
    try {
      await cancelCampaign(viewer, campaignId, key.current)
      key.current = null
      setConfirming(false)
      onChanged()
      load()
    } catch (e) {
      setError(
        e instanceof ApiError ? e.message : 'Could not cancel the campaign. Please try again.',
      )
      // A refusal is final for this click; a network failure keeps the key so a retry is the same request.
      if (e instanceof ApiError) key.current = null
      // The campaign may have changed under the page: show what is true now.
      onChanged()
      load()
    } finally {
      setBusy(false)
    }
  }

  async function extend() {
    setBusy(true)
    setError(null)
    try {
      await extendPostingDate(campaignId, extendTo)
      onChanged()
      load()
    } catch (e) {
      setError(
        e instanceof ApiError
          ? (e.problem.errors?.lastPostingDate ?? e.message)
          : 'Could not extend the posting date. Please try again.',
      )
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="fl-card fl-section fl-stack" aria-label="Cancel campaign">
      <h2 className="fl-card__title">
        {cancelledText
          ? 'Cancelled'
          : options.stage === 'WORK_STARTED' && options.canCancel
            ? 'Cancel and open a dispute'
            : 'Cancel this campaign'}
      </h2>
      {cancelledText && <p>{cancelledText}</p>}
      {!cancelledText && (
        <p className={options.canCancel ? undefined : 'fl-hint'}>
          {whatCancelDoes(viewer, options)}
        </p>
      )}
      {error && (
        <div className="fl-alert fl-alert--danger" role="alert">
          <Icon name="alert" />
          <div>{error}</div>
        </div>
      )}
      {options.canCancel && !confirming && (
        <div className="fl-actions">
          <button
            className="fl-btn fl-btn--outline"
            type="button"
            onClick={() => setConfirming(true)}
          >
            {options.stage === 'WORK_STARTED' ? 'Open a dispute' : 'Cancel campaign'}
          </button>
        </div>
      )}
      {options.canCancel && confirming && (
        <div className="fl-actions">
          <button
            className="fl-btn fl-btn--danger"
            type="button"
            disabled={busy}
            onClick={() => void confirmCancel()}
          >
            {busy
              ? 'Working...'
              : options.stage === 'WORK_STARTED'
                ? 'Yes, open the dispute'
                : 'Yes, cancel the campaign'}
          </button>
          <button
            className="fl-btn fl-btn--outline"
            type="button"
            disabled={busy}
            onClick={() => {
              setConfirming(false)
              key.current = null
            }}
          >
            {options.stage === 'WORK_STARTED' ? 'Do nothing' : 'Keep the campaign'}
          </button>
        </div>
      )}
      {viewer === 'brand' && options.canExtendPosting && (
        <div className="fl-stack">
          <p>
            Instead, you can extend the last posting date
            {options.lastPostingDate ? ` (now ${dateOnly(options.lastPostingDate)})` : ''}. You can
            do this once.
          </p>
          <div className="fl-actions">
            <label>
              New last posting date{' '}
              <input
                type="date"
                value={extendTo}
                min={inDays(1)}
                onChange={(event) => setExtendTo(event.target.value)}
              />
            </label>
            <button
              className="fl-btn fl-btn--outline"
              type="button"
              disabled={busy || extendTo === ''}
              onClick={() => void extend()}
            >
              Extend posting date
            </button>
          </div>
        </div>
      )}
      {viewer === 'brand' && options.postingExtensionUsed && !cancelledText && (
        <p className="fl-hint">The posting date was already extended once.</p>
      )}
    </section>
  )
}
