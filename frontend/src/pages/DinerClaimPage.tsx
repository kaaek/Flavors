import { useCallback, useEffect, useState } from 'react'
import { QRCodeSVG } from 'qrcode.react'
import { useLocation } from 'react-router-dom'
import { getClaim, isClaimToken, type OfferClaim } from '../api/claims'
import { ApiError } from '../api/client'
import { useFetchWith } from '../layout/useFetch'
import { OfferTerms } from './OfferTerms'
import './creatorStorefront.css'

export function DinerClaimPage() {
  const token = useLocation().hash.slice(1)
  if (!isClaimToken(token)) {
    return (
      <main className="storefront-shell">
        <h1>Claim not found</h1>
        <p>Open your original claim link or return to the storefront.</p>
      </main>
    )
  }
  return <ClaimContent key={token} token={token} />
}

function ClaimContent({ token }: { token: string }) {
  const load = useCallback(async () => {
    try {
      return await getClaim(token)
    } catch (e) {
      if (e instanceof ApiError && e.status === 404) return null
      throw e
    }
  }, [token])
  const result = useFetchWith(load)
  const [latest, setLatest] = useState<OfferClaim | null>(null)
  const initial = result.status === 'ready' ? result.data : null
  const current = latest ?? initial
  const shouldPoll = current !== null && current.status !== 'REDEEMED'

  useEffect(() => {
    if (!shouldPoll) return
    let stopped = false
    let timer = window.setTimeout(poll, 5000)
    async function poll() {
      try {
        const claim = await getClaim(token)
        if (stopped) return
        setLatest(claim)
        if (claim.status === 'REDEEMED') return
      } catch {
        // Keep the last known status during a temporary connection failure.
      }
      if (!stopped) timer = window.setTimeout(poll, 5000)
    }
    return () => {
      stopped = true
      window.clearTimeout(timer)
    }
  }, [shouldPoll, token])

  if (result.status === 'loading') {
    return (
      <main className="storefront-shell" aria-busy="true">
        Loading your claim…
      </main>
    )
  }
  if (current === null) {
    const missing = result.status === 'ready'
    return (
      <main className="storefront-shell">
        <h1>{missing ? 'Claim not found' : 'Could not load your claim'}</h1>
        <p>{missing ? 'Check your original claim link.' : 'Refresh the page to try again.'}</p>
      </main>
    )
  }

  const { offer, status } = current
  return (
    <main className="storefront-shell storefront-claim-page">
      <article className="storefront-offer">
        <span className="storefront-discount">{offer.discountPercent}% off</span>
        <h1>{offer.restaurant}</h1>
        {status === 'UNUSED' && (
          <>
            <p>Show your QR code at the till when you pay.</p>
            <div className="fl-qr storefront-claim-code">
              <QRCodeSVG value={token} marginSize={4} size={216} title="Your personal QR code" />
            </div>
            <p>Save this page to open your code again.</p>
          </>
        )}
        {status === 'REDEEMED' && <p role="status">Redeemed</p>}
        {status === 'UNAVAILABLE' && <p>This offer is no longer available.</p>}
        <OfferTerms offer={offer} />
      </article>
    </main>
  )
}
