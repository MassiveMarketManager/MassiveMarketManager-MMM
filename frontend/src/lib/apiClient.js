// In production the frontend is served by the backend (same origin),
// so API_BASE_URL should be empty. For local dev, override via .env.local
const API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? ""

export const TOKEN_STORAGE_KEY = "mmm_access_token"
export const REFRESH_STORAGE_KEY = "mmm_refresh_token"

export function getAccessToken() {
  return localStorage.getItem(TOKEN_STORAGE_KEY)
}

export function setAuthTokens({ accessToken, refreshToken }) {
  if (accessToken) localStorage.setItem(TOKEN_STORAGE_KEY, accessToken)
  if (refreshToken) localStorage.setItem(REFRESH_STORAGE_KEY, refreshToken)
}

export function clearAuthTokens() {
  localStorage.removeItem(TOKEN_STORAGE_KEY)
  localStorage.removeItem(REFRESH_STORAGE_KEY)
}

/**
 * Texts for the error codes the backend sends as {"error": "<CODE>"}. The backend never sends
 * messages, stack traces or validation details (spring.web.error.include-message=never), so
 * anything else gets a text by status. A new endpoint with errors the user can act on (e.g.
 * "insufficient balance") returns its own code, and its text is added here.
 */
const ERROR_MESSAGES = {
  INVALID_CREDENTIALS: "Wrong email or password.",
  INVALID_LINK: "This link cannot be used. Sign up again with your email address to get a new one.",
  LINK_EXPIRED: "This link has expired. Sign up again with your email address to get a new one.",
  ALREADY_CONFIRMED: "This email address is already confirmed. You can sign in.",
  INVALID_LINK_OR_EMAIL: "This is not the email address this link was sent to.",
  PASSWORD_COMPROMISED: "This password is easy to guess or has appeared in a data breach. Please choose another one.",
  SERVER_BUSY: "The server is busy. Please wait a few seconds and try again.",
}

/** Rounded up, so nobody comes back too early. */
function waitingTime(seconds) {
  const unit = (n, name) => `${n} ${name}${n === 1 ? "" : "s"}`
  if (seconds < 60) return unit(seconds, "second")
  const minutes = Math.ceil(seconds / 60)
  return minutes < 60 ? unit(minutes, "minute") : `about ${unit(Math.ceil(minutes / 60), "hour")}`
}

/** @param retryAfter seconds, or null if the server did not say */
function tryAgain(retryAfter) {
  return retryAfter ? `Please try again in ${waitingTime(retryAfter)}.` : "Please wait a while and try again."
}

function messageFor(status, code, retryAfter) {
  if (code === "SIGN_UP_CLOSED") return `Sign-up is closed at the moment. ${tryAgain(retryAfter)}`
  if (status === 429) return `Too many attempts. ${tryAgain(retryAfter)}`
  return ERROR_MESSAGES[code] ?? messageForStatus(status)
}

function messageForStatus(status) {
  if (status === 400) return "Please check your input."
  if (status === 401) return "Please sign in."
  if (status === 403) return "You are not allowed to do this."
  if (status === 413) return "The request is too large."
  return "Something went wrong. Please try again later."
}

export class ApiError extends Error {
  constructor(status, payload, retryAfter = null) {
    // Only the backend's own codes (UPPER_SNAKE). Spring's default error body also has an "error"
    // field, holding the reason phrase ("Bad Request"); that is not a code.
    const code = payload && typeof payload === "object" && typeof payload.error === "string"
      && /^[A-Z][A-Z0-9_]*$/.test(payload.error)
      ? payload.error
      : null
    super(messageFor(status, code, retryAfter))
    this.name = "ApiError"
    this.status = status
    /** The backend's error code, e.g. "LINK_EXPIRED", or null. */
    this.code = code
    /** Seconds until it makes sense to try again (429, 503), or null. */
    this.retryAfter = retryAfter
  }
}

/**
 * Core request function. Automatically:
 * - prefixes paths with VITE_API_BASE_URL
 * - serializes body to JSON
 * - attaches Authorization: Bearer if a token is stored (unless auth: false)
 * - parses JSON response (or returns null for 204)
 * - throws ApiError on non-2xx
 */
export async function request(path, { method = "GET", body, auth = true, headers = {} } = {}) {
  const url = path.startsWith("http") ? path : `${API_BASE_URL}${path}`

  const finalHeaders = {
    Accept: "application/json",
    ...headers,
  }

  if (body !== undefined) {
    finalHeaders["Content-Type"] = "application/json"
  }

  if (auth) {
    const token = getAccessToken()
    if (token) {
      finalHeaders["Authorization"] = `Bearer ${token}`
    }
  }

  let res
  try {
    res = await fetch(url, {
      method,
      headers: finalHeaders,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    })
  } catch {
    throw new ApiError(0, null) // network error: no response at all
  }

  if (res.status === 202 || res.status === 204) return null

  const contentType = res.headers.get("content-type") || ""
  const isJson = contentType.includes("application/json")
  const payload = isJson ? await res.json().catch(() => null) : await res.text()

  if (!res.ok) {
    // Whole seconds from our backend; a proxy may send a date instead, which is not worth parsing.
    const retryAfter = res.headers.get("retry-after") ?? ""
    throw new ApiError(res.status, payload, /^\d{1,6}$/.test(retryAfter) ? Number(retryAfter) : null)
  }

  return payload
}

export const apiClient = {
  get: (path, opts) => request(path, { ...opts, method: "GET" }),
  post: (path, body, opts) => request(path, { ...opts, method: "POST", body }),
  put: (path, body, opts) => request(path, { ...opts, method: "PUT", body }),
  patch: (path, body, opts) => request(path, { ...opts, method: "PATCH", body }),
  delete: (path, opts) => request(path, { ...opts, method: "DELETE" }),
}
