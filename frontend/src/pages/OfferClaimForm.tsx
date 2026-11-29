import { useState, type FormEvent } from 'react'
import { useNavigate } from 'react-router-dom'
import { claimOffer } from '../api/claims'
import { ApiError } from '../api/client'

export function OfferClaimForm({ offerId, onCancel }: { offerId: number; onCancel: () => void }) {
  const [phone, setPhone] = useState('')
  const [consent, setConsent] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const navigate = useNavigate()

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy) return
    if (!consent) {
      setError('Accept the consent notice to get your QR code.')
      return
    }
    setBusy(true)
    setError(null)
    try {
      const claim = await claimOffer(offerId, phone, consent)
      if (!claim.qrToken) throw new Error('Missing claim token')
      navigate({ pathname: '/claim', hash: claim.qrToken })
    } catch (e) {
      setError(e instanceof ApiError ? e.message : 'Could not get your QR code. Please try again.')
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="fl-stack storefront-claim-form" onSubmit={submit}>
      <label className="fl-field">
        <span>Phone number</span>
        <input
          className="fl-input"
          type="tel"
          autoComplete="tel"
          name="phone"
          required
          maxLength={40}
          value={phone}
          disabled={busy}
          onChange={(e) => setPhone(e.currentTarget.value)}
        />
      </label>
      <label className="storefront-consent">
        <input
          type="checkbox"
          checked={consent}
          disabled={busy}
          onChange={(e) => setConsent(e.currentTarget.checked)}
        />
        <span>
          I agree to let Flavors use my phone number to manage this claim and enforce its limit.
        </span>
      </label>
      {error && <p role="alert">{error}</p>}
      <button className="fl-btn fl-btn--primary" type="submit" disabled={busy}>
        {busy ? 'Getting your code…' : 'Get my QR code'}
      </button>
      <button className="fl-btn fl-btn--outline" type="button" disabled={busy} onClick={onCancel}>
        Cancel
      </button>
    </form>
  )
}
