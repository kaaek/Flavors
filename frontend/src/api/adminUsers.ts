import type { Role } from '../auth/authContext'
import { apiFetch } from './client'
import { toQueryString, type SearchPage } from './creatorSearch'

export type AccountStatus = 'ACTIVE' | 'SUSPENDED' | 'PENDING_PROFILE'

export interface AdminUser {
  id: number
  email: string
  role: Role
  status: AccountStatus
}

export interface AdminUserParams {
  q?: string
  role?: Role | ''
  status?: AccountStatus | ''
  page?: number
  size?: number
}

/** FR-F21.1: every account with its role and status, sorted by email. */
export function listAdminUsers({ q, role, status, page, size }: AdminUserParams) {
  return apiFetch<SearchPage<AdminUser>>(
    `/api/admin/users${toQueryString({ q, role, status, page, size })}`,
  )
}

export function suspendUser(id: number, reason: string) {
  return apiFetch<AdminUser>(`/api/admin/users/${id}/suspend`, {
    method: 'POST',
    body: { reason },
  })
}
