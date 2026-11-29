import { useEffect, useState } from 'react'
import { apiFetch } from '../api/client'

interface Campaign {
  id: number
  name: string
  brandId: number
  creatorId: number | null
  status: string
  contentRequirements: string | null
  removable: boolean
}

export function AdminCampaignPage() {
  const [campaigns, setCampaigns] = useState<Campaign[]>([])
  const [selected, setSelected] = useState<Campaign | null>(null)
  const [reason, setReason] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    apiFetch<Campaign[]>('/api/admin/campaigns')
      .then(setCampaigns)
      .catch((err: Error) => setError(err.message))
  }, [])

  async function openCampaign(id: number) {
    setError('')
    setReason('')

    try {
      const campaign = await apiFetch<Campaign>(
        `/api/admin/campaigns/${id}`,
      )
      setSelected(campaign)
    } catch (err) {
      setError((err as Error).message)
    }
  }

  async function removeCampaign() {
    if (!selected || busy) return

    if (!reason.trim()) {
      setError('A removal reason is required.')
      return
    }

    setBusy(true)
    setError('')

    try {
      const updated = await apiFetch<Campaign>(
        `/api/admin/campaigns/${selected.id}/removal`,
        {
          method: 'POST',
          body: { reason: reason.trim() },
        },
      )

      setCampaigns((previous) =>
        previous.map((campaign) =>
          campaign.id === updated.id ? updated : campaign,
        ),
      )

      setSelected(updated)
      setReason('')
    } catch (err) {
      setError((err as Error).message)
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="fl-page">
      <h1>Campaigns</h1>

      {error && <p role="alert">{error}</p>}

      <table>
        <thead>
          <tr>
            <th>Campaign</th>
            <th>Status</th>
            <th>Action</th>
          </tr>
        </thead>

        <tbody>
          {campaigns.map((campaign) => (
            <tr key={campaign.id}>
              <td>{campaign.name}</td>
              <td>{campaign.status}</td>
              <td>
                <button onClick={() => openCampaign(campaign.id)}>
                  View
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </table>

      {selected && (
        <section>
          <h2>{selected.name}</h2>

          <p>Status: {selected.status}</p>
          <p>Brand ID: {selected.brandId}</p>
          <p>Creator ID: {selected.creatorId ?? 'None'}</p>
          <p>{selected.contentRequirements}</p>

          {selected.removable && (
            <form
              onSubmit={(event) => {
                event.preventDefault()
                void removeCampaign()
              }}
            >
              <label htmlFor="removalReason">
                Removal reason
              </label>

              <textarea
                id="removalReason"
                value={reason}
                onChange={(event) => setReason(event.target.value)}
                required
              />

              <button type="submit" disabled={busy}>
                {busy ? 'Removing...' : 'Remove campaign'}
              </button>
            </form>
          )}
        </section>
      )}
    </main>
  )
}