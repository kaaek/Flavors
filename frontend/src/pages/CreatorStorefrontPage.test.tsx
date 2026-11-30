import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { apiFetch } from '../api/client'
import { CreatorStorefrontPage } from './CreatorStorefrontPage'
import { DinerClaimPage } from './DinerClaimPage'

vi.mock('../api/client', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../api/client')>()),
  apiFetch: vi.fn(),
}))
const fetchMock = vi.mocked(apiFetch)

beforeEach(() => {
  fetchMock.mockReset()
})

function page() {
  return render(
    <MemoryRouter initialEntries={['/s/lara-eats']}>
      <Routes>
        <Route path="/s/:slug" element={<CreatorStorefrontPage />} />
        <Route path="/claim" element={<DinerClaimPage />} />
      </Routes>
    </MemoryRouter>,
  )
}

describe('public creator storefront', () => {
  it('shows live offer and restrictions without requiring an account', async () => {
    fetchMock.mockResolvedValue({
      displayName: 'Lara Eats',
      bio: 'Food creator',
      foodCategory: 'Burgers',
      location: 'Beirut',
      slug: 'lara-eats',
      offers: [
        {
          id: 1,
          restaurant: 'Burger House',
          discountPercent: 20,
          expiresOn: '2030-02-01',
          validDays: ['MONDAY'],
          validFrom: '12:00',
          validTo: '17:00',
          minPurchaseCents: 2000,
          perPersonLimit: 1,
          branches: [{ name: 'Downtown', location: 'Beirut' }],
        },
      ],
    })
    page()
    expect(await screen.findByText('Lara Eats')).toBeInTheDocument()
    expect(screen.getByText('20% off')).toBeInTheDocument()
    expect(screen.getByText('Burger House')).toBeInTheDocument()
    expect(screen.getByText(/Downtown · Beirut/)).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith('/api/public/storefronts/lara-eats')
  })

  it('shows no offers yet for an approved creator without live offers', async () => {
    fetchMock.mockResolvedValue({
      displayName: 'Lara',
      bio: null,
      foodCategory: 'Food',
      location: 'Beirut',
      slug: 'lara-eats',
      offers: [],
    })
    page()
    expect(await screen.findByText('No offers yet')).toBeInTheDocument()
  })

  it('asks for consent then sends the diner to the personal QR and conditions', async () => {
    const diner = userEvent.setup()
    const token = 'a'.repeat(43)
    const offer = {
      id: 7,
      restaurant: 'Burger House',
      discountPercent: 20,
      expiresOn: '2030-02-01',
      validDays: ['MONDAY'],
      validFrom: '12:00',
      validTo: '17:00',
      minPurchaseCents: 2000,
      perPersonLimit: 1,
      branches: [{ name: 'Downtown', location: 'Beirut' }],
    }
    fetchMock
      .mockResolvedValueOnce({ displayName: 'Lara', offers: [offer] })
      .mockResolvedValueOnce({ qrToken: token, status: 'UNUSED', offer })
      .mockResolvedValueOnce({ qrToken: null, status: 'UNUSED', offer })
    page()
    await diner.click(await screen.findByRole('button', { name: 'Claim offer' }))
    await diner.type(screen.getByRole('textbox', { name: 'Phone number' }), '+1 202 555 0123')
    await diner.click(screen.getByRole('button', { name: 'Get my QR code' }))
    expect(screen.getByRole('alert')).toHaveTextContent('Accept the consent notice')
    expect(fetchMock).toHaveBeenCalledTimes(1)

    await diner.click(screen.getByRole('checkbox'))
    await diner.click(screen.getByRole('button', { name: 'Get my QR code' }))
    expect(await screen.findByTitle('Your personal QR code')).toBeInTheDocument()
    expect(screen.getByText('Valid until 2030-02-01')).toBeInTheDocument()
    expect(screen.getByText(/Downtown/)).toBeInTheDocument()
    expect(screen.queryByText('+1 202 555 0123')).not.toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith('/api/public/offers/7/claims', {
      method: 'POST',
      body: { phone: '+1 202 555 0123', consentAccepted: true },
    })
    expect(fetchMock).toHaveBeenCalledWith('/api/public/claims', {
      headers: { 'X-Claim-Token': token },
    })
  })

  it('handles missing or suspended storefronts safely', async () => {
    fetchMock.mockRejectedValue(new Error('Not found'))
    page()
    expect(await screen.findByText('Storefront not available')).toBeInTheDocument()
  })

  it('replaces the active QR with Redeemed after the claim status changes', async () => {
    vi.useFakeTimers()
    try {
      const token = 'a'.repeat(43)
      const offer = {
        restaurant: 'Burger House',
        discountPercent: 20,
        expiresOn: '2030-02-01',
        validDays: ['MONDAY'],
        branches: [],
        minPurchaseCents: 0,
        perPersonLimit: 1,
      }
      fetchMock
        .mockResolvedValueOnce({ status: 'UNUSED', offer })
        .mockResolvedValueOnce({ status: 'REDEEMED', offer })
      await act(async () => {
        render(
          <MemoryRouter initialEntries={[`/claim#${token}`]}>
            <DinerClaimPage />
          </MemoryRouter>,
        )
      })
      expect(screen.getByTitle('Your personal QR code')).toBeInTheDocument()
      await act(() => vi.advanceTimersByTimeAsync(5000))
      expect(screen.getByRole('status')).toHaveTextContent('Redeemed')
      expect(screen.queryByTitle('Your personal QR code')).not.toBeInTheDocument()
      await act(() => vi.advanceTimersByTimeAsync(10000))
      expect(fetchMock).toHaveBeenCalledTimes(2)
    } finally {
      vi.useRealTimers()
    }
  })
})
