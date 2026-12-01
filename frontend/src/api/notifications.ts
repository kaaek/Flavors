import { apiFetch } from './client'

/** UC-F18.1. One row of the bell's list; campaignId lets the screen open the campaign (FR-F18.3). */
export interface AppNotification {
  id: number
  /** Null for an event that has no campaign. */
  campaignId: number | null
  type: string
  message: string
  read: boolean
  createdAt: string
}

/** The latest notifications of the logged-in user, newest first (the server sends at most 50). */
export function listNotifications(): Promise<AppNotification[]> {
  return apiFetch<AppNotification[]>('/api/notifications')
}

export async function unreadNotificationCount(): Promise<number> {
  const result = await apiFetch<{ count: number }>('/api/notifications/unread-count')
  return result.count
}

export function markNotificationRead(id: number): Promise<void> {
  return apiFetch<void>(`/api/notifications/${id}/read`, { method: 'POST' })
}

export function markAllNotificationsRead(): Promise<void> {
  return apiFetch<void>('/api/notifications/read-all', { method: 'POST' })
}
