import type { StorefrontOffer } from '../api/storefront'

const dayLabel = (day: string) =>
  day
    .slice(0, 3)
    .toLowerCase()
    .replace(/^./, (c) => c.toUpperCase())

export function OfferTerms({ offer }: { offer: StorefrontOffer }) {
  return (
    <>
      <p>Valid until {offer.expiresOn}</p>
      <p>Valid days: {offer.validDays.map(dayLabel).join(', ')}</p>
      <p>
        Hours:{' '}
        {offer.validFrom && offer.validTo ? `${offer.validFrom}–${offer.validTo}` : 'All day'}
      </p>
      <p>Minimum purchase: ${(offer.minPurchaseCents / 100).toFixed(2)}</p>
      <p>Limit: {offer.perPersonLimit} per person</p>
      <div className="storefront-locations">
        <strong>Participating branches</strong>
        {offer.branches.length > 0 ? (
          <ul>
            {offer.branches.map((branch, index) => (
              <li key={`${index}-${branch.name}`}>
                {branch.name} · {branch.location}
              </li>
            ))}
          </ul>
        ) : (
          <p>Ask the restaurant for participating locations.</p>
        )}
      </div>
    </>
  )
}
