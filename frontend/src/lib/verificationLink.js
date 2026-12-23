// The confirmation link from the invitation mail is /auth/verify#token=<token>. The token is in the
// fragment, so the browser never sends it to any server (logs, Referer). It is moved into memory
// and removed from the address bar before the app starts, so it is not left in the history, in
// bookmarks or in a shared screenshot, and no script that runs later can read it from the URL.
// Memory only, on purpose: after a reload the page asks to open the link from the mail again.

const VERIFY_PATH = "/auth/verify"

let token = null
const listeners = new Set()

function takeVerificationLinkFromUrl() {
  const { pathname, hash, search } = window.location
  if (pathname !== VERIFY_PATH) return false
  if (hash) {
    token = new URLSearchParams(hash.slice(1)).get("token") || null
  }
  if (hash || search) {
    // Also drops an old-style ?token=: such links are no longer sent and do not work.
    window.history.replaceState(window.history.state, "", VERIFY_PATH)
  }
  return Boolean(hash)
}

// A link opened in a tab that already shows the page changes only the fragment: no reload, so
// the module does not run again. Take that token too, and let the page start over with it.
window.addEventListener("hashchange", () => {
  if (takeVerificationLinkFromUrl()) {
    listeners.forEach((listener) => listener(token))
  }
})

/** Calls the listener with each token that arrives without a page load; returns the unsubscribe. */
export function onVerificationToken(listener) {
  listeners.add(listener)
  return () => listeners.delete(listener)
}

export function verificationToken() {
  return token
}

/** After the link has been used: nothing keeps it around. */
export function forgetVerificationToken() {
  token = null
}

// Runs when this module is evaluated; main.jsx imports it first, before every other module.
takeVerificationLinkFromUrl()
