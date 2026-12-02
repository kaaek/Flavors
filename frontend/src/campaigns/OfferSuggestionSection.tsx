import { useCallback, useState, type FormEvent } from 'react'
import { ApiError } from '../api/client'
import { getOfferSuggestion, saveOfferSuggestion } from '../api/offers'
import { useFetchWith } from '../layout/useFetch'

const MAX_LENGTH = 1000

export function OfferSuggestionSection({
  campaignId,
  role,
  editable = false,
}: {
  campaignId: number
  role: 'brand' | 'creator'
  editable?: boolean
}) {
  const load = useCallback(() => getOfferSuggestion(role, campaignId), [role, campaignId])
  const suggestion = useFetchWith(load)
  const heading = role === 'brand' ? "Creator's offer suggestion" : 'Suggest a follower offer'
  return (
    <section className="fl-card fl-section fl-stack" aria-label={heading}>
      <h2>{heading}</h2>
      {role === 'creator' && <p>The brand decides the final offer.</p>}
      {suggestion.status === 'loading' && <p aria-busy="true">Loading suggestion…</p>}
      {suggestion.status === 'error' && (
        <p className="fl-alert fl-alert--danger" role="alert">
          Could not load the offer suggestion.
        </p>
      )}
      {suggestion.status === 'ready' &&
        (role === 'creator' ? (
          <SuggestionEditor
            campaignId={campaignId}
            editable={editable}
            initialText={suggestion.data?.text}
          />
        ) : (
          <SuggestionText text={suggestion.data?.text} />
        ))}
    </section>
  )
}

function SuggestionText({ text }: { text?: string }) {
  return text ? (
    <p style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>{text}</p>
  ) : (
    <p>No offer suggestion has been submitted.</p>
  )
}

function SuggestionEditor({
  campaignId,
  editable,
  initialText,
}: {
  campaignId: number
  editable: boolean
  initialText?: string
}) {
  const [saved, setSaved] = useState(initialText)
  const [text, setText] = useState(initialText ?? '')
  const [saving, setSaving] = useState(false)
  const [locked, setLocked] = useState(false)
  const [error, setError] = useState('')
  const [success, setSuccess] = useState(false)

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setError('')
    setSuccess(false)
    const trimmed = text.trim()
    if (!trimmed || [...trimmed].length > MAX_LENGTH) {
      setError('Enter an offer suggestion of 1 to 1,000 characters.')
      return
    }
    setSaving(true)
    try {
      const suggestion = await saveOfferSuggestion(campaignId, trimmed)
      setSaved(suggestion.text)
      setText(suggestion.text)
      setSuccess(true)
    } catch (error) {
      if (error instanceof ApiError && error.status === 409) setLocked(true)
      setError(error instanceof ApiError ? error.message : 'Could not save the offer suggestion.')
    } finally {
      setSaving(false)
    }
  }

  return (
    <>
      {editable && !locked ? (
        <form className="fl-stack" onSubmit={(event) => void save(event)}>
          <div className="fl-field">
            <label className="fl-label" htmlFor="offer-suggestion">
              Your suggestion
            </label>
            <textarea
              id="offer-suggestion"
              className="fl-textarea"
              rows={3}
              value={text}
              disabled={saving}
              onChange={(event) => {
                setText(event.target.value)
                setSuccess(false)
              }}
            />
          </div>
          <div>
            <button className="fl-btn fl-btn--outline" type="submit" disabled={saving}>
              {saving ? 'Saving suggestion…' : 'Save suggestion'}
            </button>
          </div>
        </form>
      ) : (
        <SuggestionText text={saved} />
      )}
      {error && (
        <p className="fl-alert fl-alert--danger" role="alert">
          {error}
        </p>
      )}
      {success && (
        <p className="fl-alert fl-alert--success" role="status">
          Suggestion saved.
        </p>
      )}
    </>
  )
}
