import { useEffect, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import {
  listNotifications,
  markAllNotificationsRead,
  markNotificationRead,
  unreadNotificationCount,
  type AppNotification,
} from '../api/notifications'
import type { Role } from '../auth/authContext'
import { LOCALE } from '../lib/locale'
import { Icon } from './Icon'

/** How often the unread count is looked up while a page stays open (it is also looked up on every page change). */
const REFRESH_MS = 60_000

type BellRole = Exclude<Role, 'ADMIN'>

/** The campaign page of the user's own area (FR-F18.3): /brand/campaigns/:id or /creator/campaigns/:id. */
export function campaignPath(role: BellRole, campaignId: number) {
  return `/${role.toLowerCase()}/campaigns/${campaignId}`
}

const itemClass = (n: AppNotification) =>
  n.read ? 'fl-bell__item' : 'fl-bell__item fl-bell__item--unread'

function NotificationText({ n }: { n: AppNotification }) {
  return (
    <>
      {n.message}
      <span className="fl-bell__time">
        {new Date(n.createdAt).toLocaleString(LOCALE, { dateStyle: 'medium', timeStyle: 'short' })}
      </span>
    </>
  )
}

/**
 * The bell in the top bar (UC-F18.1): the unread count and, when opened, the latest notifications. Like the admin's
 * Approvals badge, the count is a hint: when the server cannot answer, the number is simply not shown. Every status is
 * also visible on the pages themselves (FR-F18.5), so nothing depends on the bell.
 */
export function NotificationBell({ role }: { role: BellRole }) {
  const [unread, setUnread] = useState<number | null>(null)
  const [open, setOpen] = useState(false)
  const [items, setItems] = useState<AppNotification[] | null>(null)
  const [failed, setFailed] = useState(false)
  const { pathname } = useLocation()

  useEffect(() => {
    let cancelled = false
    const load = () =>
      unreadNotificationCount()
        .then((count) => !cancelled && setUnread(count))
        .catch(() => !cancelled && setUnread(null))
    load()
    const timer = setInterval(load, REFRESH_MS)
    return () => {
      cancelled = true
      clearInterval(timer)
    }
  }, [pathname])

  function toggle() {
    const next = !open
    setOpen(next)
    if (!next) return
    setFailed(false)
    listNotifications()
      .then(setItems)
      .catch(() => setFailed(true))
  }

  function openNotification(notification: AppNotification) {
    setOpen(false)
    if (!notification.read) {
      markNotificationRead(notification.id)
        .then(() => setUnread((count) => (count === null ? count : Math.max(0, count - 1))))
        .catch(() => undefined)
    }
  }

  /** Where a notification leads (FR-F18.3): its campaign, or the profile status for a review of the creator. */
  function target(notification: AppNotification): string | null {
    if (notification.campaignId !== null) return campaignPath(role, notification.campaignId)
    if (
      role === 'CREATOR' &&
      (notification.type === 'CREATOR_APPROVED' || notification.type === 'CREATOR_REJECTED')
    )
      return '/creator/status'
    return null
  }

  function readAll() {
    markAllNotificationsRead()
      .then(() => {
        setUnread(0)
        setItems((list) => list && list.map((n) => ({ ...n, read: true })))
      })
      .catch(() => undefined)
  }

  const label = unread ? `Notifications, ${unread} unread` : 'Notifications'

  return (
    <div className="fl-bell" onKeyDown={(event) => event.key === 'Escape' && setOpen(false)}>
      <button
        type="button"
        className="fl-navlink"
        aria-label={label}
        aria-haspopup="true"
        aria-expanded={open}
        onClick={toggle}
      >
        <Icon name="bell" />
        {unread !== null && unread > 0 && <span className="fl-count">{unread}</span>}
      </button>
      {open && (
        <div className="fl-bell__panel">
          {failed && <p className="fl-bell__empty">Could not load notifications.</p>}
          {!failed && items === null && <p className="fl-bell__empty">Loading…</p>}
          {!failed && items !== null && items.length === 0 && (
            <p className="fl-bell__empty">No notifications yet.</p>
          )}
          {!failed && items !== null && items.length > 0 && (
            <>
              <div className="fl-bell__head">
                <span>Notifications</span>
                {items.some((n) => !n.read) && (
                  <button type="button" className="fl-bell__action" onClick={readAll}>
                    Mark all as read
                  </button>
                )}
              </div>
              <ul className="fl-bell__list">
                {items.map((n) => (
                  <li key={n.id}>
                    {target(n) === null ? (
                      <button
                        type="button"
                        className={itemClass(n)}
                        onClick={() => openNotification(n)}
                      >
                        <NotificationText n={n} />
                      </button>
                    ) : (
                      <Link
                        to={target(n)!}
                        className={itemClass(n)}
                        onClick={() => openNotification(n)}
                      >
                        <NotificationText n={n} />
                      </Link>
                    )}
                  </li>
                ))}
              </ul>
            </>
          )}
        </div>
      )}
    </div>
  )
}
