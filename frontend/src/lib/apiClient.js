/**
 * Texts for the error codes the backend sends as {"error": "<CODE>"}. The backend never sends
 * messages, stack traces or validation details (spring.web.error.include-message=never), so
 * anything else gets a text by status. A new endpoint with errors the user can act on (e.g.
 * "insufficient balance") returns its own code, and its text is added here.
 */
const ERROR_MESSAGES = {
  INVALID_CREDENTIALS: "Wrong email or password.",
  INVALID_LINK: "This link cannot be used. Ask the person who invited you for a new invitation.",
  LINK_EXPIRED: "This link has expired. Ask the person who invited you for a new invitation.",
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
 * The address the browser would really use, if it belongs to our API. Tokens and passwords go through
 * request(), so anything else is refused. Resolved before the comparison, because "//host/", "/\host/",
 * "/api/../", tabs and other spellings only show their real target then.
 */
function apiUrl(path, baseUrl, pageUrl) {
  const api = new URL(`${baseUrl}/api/`, pageUrl)
  const url = new URL(`${baseUrl}${path}`, pageUrl)
  if (url.origin !== api.origin || !url.pathname.startsWith(api.pathname)) {
    throw new TypeError("Refused: this address does not belong to our API")
  }
  return url.href
}

/**
 * Creates the core request function. It automatically:
 * - refuses addresses outside our API
 * - prefixes paths with baseUrl
 * - serializes body to JSON
 * - attaches Authorization: Bearer if a token is given
 * - parses JSON response (or returns null for 204)
 * - throws ApiError on non-2xx
 */
export function createRequest({ fetch, pageUrl, baseUrl = "" }) {
  return async function request(path, { method = "GET", body, token, headers = {}, keepalive = false, signal } = {}) {
    const url = apiUrl(path, baseUrl, pageUrl)

    const finalHeaders = {
      Accept: "application/json",
      ...headers,
    }

    if (body !== undefined) {
      finalHeaders["Content-Type"] = "application/json"
    }

    if (token) {
      finalHeaders["Authorization"] = `Bearer ${token}`
    }

    let res
    try {
      res = await fetch(url, {
        method,
        headers: finalHeaders,
        body: body !== undefined ? JSON.stringify(body) : undefined,
        keepalive,
        signal,
        redirect: "error", // the API never redirects, and nobody else may name the next address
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
}
