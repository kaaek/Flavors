import { useEffect, useState } from 'react'
import { apiFetch } from '../api/client'

interface PaymentRow {
  campaignId: number
  campaignName: string
  brandId: number
  brandName: string
  creatorId: number | null
  creatorName: string
  escrowStatus: string | null
  displayStatus: string
  amountCents: number | null
}

interface TransactionView {
  id: number
  type: string
  status: string
  amountCents: number
  createdAt: string
}

interface PaymentDetail {
  payment: PaymentRow
  history: TransactionView[]
}

function money(cents: number | null) {
  return cents === null ? '—' : `$${(cents / 100).toFixed(2)}`
}

export function AdminPaymentMonitoringPage() {
  const [payments, setPayments] = useState<PaymentRow[]>([])
  const [selected, setSelected] = useState<PaymentDetail | null>(null)
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')

  useEffect(() => {
    let active = true

    async function load() {
      try {
        const rows = await apiFetch<PaymentRow[]>('/api/admin/payments')

        if (active) {
          setPayments(rows)
          setError('')
        }
      } catch (err) {
        if (active) setError((err as Error).message)
      } finally {
        if (active) setLoading(false)
      }
    }

    void load()

    const timer = window.setInterval(load, 30000)

    return () => {
      active = false
      window.clearInterval(timer)
    }
  }, [])

  useEffect(() => {
    if (selectedId === null) return

    let active = true

    async function loadDetail() {
      try {
        const detail = await apiFetch<PaymentDetail>(`/api/admin/payments/${selectedId}`)

        if (active) setSelected(detail)
      } catch (err) {
        if (active) setError((err as Error).message)
      }
    }

    void loadDetail()

    const timer = window.setInterval(loadDetail, 30000)

    return () => {
      active = false
      window.clearInterval(timer)
    }
  }, [selectedId])

  return (
    <main className="fl-page">
      <h1>Payment monitoring</h1>

      <p>View campaign payments and escrow activity.</p>

      {error && <p role="alert">{error}</p>}

      {loading ? (
        <p>Loading payments...</p>
      ) : payments.length === 0 ? (
        <p>No campaign payments found.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>Campaign</th>
              <th>Brand</th>
              <th>Creator</th>
              <th>Amount</th>
              <th>Escrow status</th>
              <th>Details</th>
            </tr>
          </thead>

          <tbody>
            {payments.map((payment) => (
              <tr key={payment.campaignId}>
                <td>{payment.campaignName}</td>
                <td>{payment.brandName}</td>
                <td>{payment.creatorName}</td>
                <td>{money(payment.amountCents)}</td>
                <td>{payment.displayStatus}</td>

                <td>
                  <button
                    onClick={() => {
                      setSelected(null)
                      setSelectedId(payment.campaignId)
                    }}
                  >
                    View
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {selected && (
        <section>
          <h2>{selected.payment.campaignName}</h2>

          <p>Brand: {selected.payment.brandName}</p>
          <p>Creator: {selected.payment.creatorName}</p>
          <p>Status: {selected.payment.displayStatus}</p>
          <p>Amount: {money(selected.payment.amountCents)}</p>

          <h3>Payment history</h3>

          {selected.history.length === 0 ? (
            <p>No payment attempts yet.</p>
          ) : (
            <table>
              <thead>
                <tr>
                  <th>Transaction</th>
                  <th>Type</th>
                  <th>Status</th>
                  <th>Amount</th>
                  <th>Date</th>
                </tr>
              </thead>

              <tbody>
                {selected.history.map((transaction) => (
                  <tr key={transaction.id}>
                    <td>{transaction.id}</td>
                    <td>{transaction.type}</td>
                    <td>{transaction.status}</td>
                    <td>{money(transaction.amountCents)}</td>
                    <td>{new Date(transaction.createdAt).toLocaleString()}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </section>
      )}
    </main>
  )
}
