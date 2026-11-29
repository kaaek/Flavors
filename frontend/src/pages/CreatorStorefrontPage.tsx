import { useState } from 'react'
import { useParams } from 'react-router-dom'
import { useFetch } from '../layout/useFetch'
import type { Storefront } from '../api/storefront'
import { OfferClaimForm } from './OfferClaimForm'
import { OfferTerms } from './OfferTerms'
import './creatorStorefront.css'

/** Public, no account required. */
export function CreatorStorefrontPage() {
  const { slug = '' } = useParams<{ slug: string }>()
  return <StorefrontContent key={slug} slug={slug} />
}

function StorefrontContent({ slug }: { slug: string }) {
  const [claiming, setClaiming] = useState<number | null>(null)
  const result = useFetch<Storefront>(`/api/public/storefronts/${encodeURIComponent(slug)}`)

  if (result.status === 'loading')
    return (
      <main className="storefront-shell" aria-busy="true">
        Loading storefront…
      </main>
    )
  if (result.status === 'error')
    return (
      <main className="storefront-shell">
        <h1>Storefront not available</h1>
        <p>This creator storefront could not be found.</p>
      </main>
    )

  const { data } = result
  return (
    <main className="storefront-shell">
      <header className="storefront-header">
        <span className="storefront-eyebrow">Flavors · Creator offers</span>
        <h1>{data.displayName}</h1>
        <p>
          {data.foodCategory} · {data.location}
        </p>
        {data.bio && <p>{data.bio}</p>}
      </header>
      <section aria-label="Live offers">
        <h2>Restaurant offers</h2>
        {data.offers.length === 0 ? (
          <div className="storefront-empty">
            <h3>No offers yet</h3>
            <p>Check back for new restaurant offers.</p>
          </div>
        ) : (
          <div className="storefront-offers">
            {data.offers.map((offer) => (
              <article className="storefront-offer" key={offer.id}>
                <span className="storefront-discount">{offer.discountPercent}% off</span>
                <h3>{offer.restaurant}</h3>
                <OfferTerms offer={offer} />
                {claiming === offer.id ? (
                  <OfferClaimForm offerId={offer.id} onCancel={() => setClaiming(null)} />
                ) : (
                  <button
                    className="fl-btn fl-btn--primary"
                    type="button"
                    disabled={claiming !== null}
                    onClick={() => setClaiming(offer.id)}
                  >
                    Claim offer
                  </button>
                )}
              </article>
            ))}
          </div>
        )}
      </section>
    </main>
  )
}
