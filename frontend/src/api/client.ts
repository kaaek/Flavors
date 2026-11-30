/** The JSON error body Spring sends (RFC 9457 ProblemDetail). */
export interface ProblemDetail {
  title?: string
  status?: number
  detail?: string
  reason?: string
  errors?: Record<string, string>
}

/** Thrown for any non-2xx response. `status` tells the caller what happened (401 = not logged in, 403 = wrong role). */
export class ApiError extends Error {
  readonly status: number
  readonly problem: ProblemDetail

  constructor(status: number, problem: ProblemDetail) {
    super(problem.detail ?? problem.title ?? `Request failed with status ${status}`)
    this.status = status
    this.problem = problem
  }
}

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS'])

function readCookie(name: string): string | undefined {
  const prefix = `${name}=`
  const part = document.cookie.split('; ').find((c) => c.startsWith(prefix))
  return part ? decodeURIComponent(part.slice(prefix.length)) : undefined
}

/** One refresh at a time: several calls that fail together wait for the same answer. */
let refreshing: Promise<boolean> | undefined

/**
 * The access token lives 5 minutes (docs/Architecture.md §21). When a call answers 401, the identity service
 * can swap the refresh-token cookie for a new pair; true means the caller may retry once.
 */
function refreshSession(): Promise<boolean> {
  refreshing ??= (async () => {
    try {
      const token = readCookie('XSRF-TOKEN')
      const response = await fetch('/api/auth/refresh', {
        method: 'POST',
        headers: { Accept: 'application/json', ...(token ? { 'X-XSRF-TOKEN': token } : {}) },
        credentials: 'same-origin',
      })
      return response.ok
    } catch {
      return false
    } finally {
      refreshing = undefined
    }
  })()
  return refreshing
}

/** Login, logout and refresh themselves never trigger a refresh. */
function canRefresh(path: string): boolean {
  return !path.startsWith('/api/public/auth/') && !path.startsWith('/api/auth/')
}

/**
 * fetch() for our own API. The SPA and the API share one origin, so the login cookies go along
 * automatically. For anything that changes data, the server's CSRF protection requires the value of
 * the XSRF-TOKEN cookie to be echoed in the X-XSRF-TOKEN header (docs/Architecture.md §5). A 401 caused by
 * an expired access token is repaired once with the refresh token before the caller sees an error.
 */
export async function apiFetch<T>(
  path: string,
  options: { method?: string; body?: unknown; headers?: Record<string, string> } = {},
  retried = false,
): Promise<T> {
  const method = (options.method ?? 'GET').toUpperCase()
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers }
  // File uploads: the browser writes the multipart Content-Type itself, because it must include the boundary.
  const isForm = options.body instanceof FormData

  if (options.body !== undefined && !isForm) {
    headers['Content-Type'] = 'application/json'
  }
  if (!SAFE_METHODS.has(method)) {
    const token = readCookie('XSRF-TOKEN')
    if (token) headers['X-XSRF-TOKEN'] = token
  }

  const response = await fetch(path, {
    method,
    headers,
    credentials: 'same-origin',
    body:
      options.body === undefined
        ? undefined
        : isForm
          ? (options.body as FormData)
          : JSON.stringify(options.body),
  })

  if (response.status === 401 && !retried && canRefresh(path) && (await refreshSession())) {
    return apiFetch<T>(path, options, true)
  }
  if (!response.ok) {
    // An error body may be missing or not JSON (e.g. a proxy error page); the status still tells the story.
    const problem = (await response.json().catch(() => ({}))) as ProblemDetail
    throw new ApiError(response.status, problem)
  }
  if (response.status === 204) return undefined as T
  return (await response.json()) as T
}
