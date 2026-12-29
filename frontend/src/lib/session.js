import { ApiError } from "./apiClient.js"

const SECOND = 1000
const MINUTE = 60 * SECOND

/** The only two things kept in the browser's storage, shared by all tabs. Never a token or a user. */
export const ACTIVITY_NOTE = "mmm_last_activity"
export const SIGN_OUT_NOTE = "mmm_sign_out_open"

/** Written by earlier versions. */
const OLD_TOKENS = ["mmm_access_token", "mmm_refresh_token"]

/** The server's limit as well: it refuses a larger number of inactive seconds. */
const MAX_INACTIVE = 60 * MINUTE

/** A small step back of the clock is a correction; a larger one could hide a pause. */
const CLOCK_CORRECTION = MINUTE

const ACTIVITY_NOTE_INTERVAL = 5 * SECOND
const REFRESH_AHEAD = 2 * MINUTE
const WARN_AHEAD = 5 * MINUTE
const LOCK_WAIT = 30 * SECOND

/** A new token has to live this much longer than the present one, or fetching it would never stop. */
const WORTH_REFRESHING = MINUTE
const REFRESH_INTERVAL = 5 * SECOND

/** After failed refreshes while somebody is working. */
const RETRY_DELAYS = [15 * SECOND, 30 * SECOND, MINUTE, 2 * MINUTE]

/** After a 409. The server remembers an exchange for 10 s; later the same token would count as stolen. */
const FIRST_REPEAT = SECOND / 2
const SECOND_REPEAT = 11 * SECOND - FIRST_REPEAT

/** A server that accepts the connection may still never answer. */
const REFRESH_IS_SLOW = 15 * SECOND
const LOGOUT_IS_SLOW = SECOND
const LOGOUT_LIMIT = 10 * SECOND

const HIDDEN = { user: null, error: null, restoring: false, slow: false, notice: null, endsAt: null }

/**
 * The session of this tab. The access token is only in here, and everything the browser provides is
 * passed in, so that the tests need neither a browser nor real time.
 *
 * Phases: starting (the server is being asked, nothing is shown), signedIn, unreachable (the server gave
 * no answer about the session, so nobody was signed out), signedOut.
 *
 * Notices: signOutPending (the server has not confirmed it yet), signOutOpen (it will be told at the next
 * start), otherDevices (nobody can tell the server any more: the cookie has gone, or somebody has signed
 * in since), or null.
 *
 * @param request  from createRequest()
 * @param storage  localStorage
 * @param locks    navigator.locks, or undefined in browsers without it
 * @param readCsrf the value of the CSRF cookie, or null
 * @param now      the clock; compared instead of counting timers, which stand still during sleep
 * @param reload   loads the page again
 */
export function createSession({ request, storage, locks, readCsrf, now, setTimer, clearTimer, reload }) {
  let state = { phase: "starting", ...HIDDEN }
  const listeners = new Set()

  let started = false
  let token = null // { value, expiresAt, csrf: the cookie that belongs to it }
  // The CSRF value of the session this tab means: the one it last got a token for, or was told to ask about.
  let askedAbout = null
  let userId = null
  let endsAt = 0
  let warningClosed = null // the CSRF value of the session it was closed for: a refresh keeps it
  let timer = null
  let seenAt = 0

  let refreshing = null
  let refreshedAt = 0
  let failure = null
  let failures = 0
  let retryAt = 0

  // Goes up when somebody signs in or out: an answer to an older question no longer counts.
  let generation = 0

  function set(change) {
    state = { ...state, ...change }
    listeners.forEach((listener) => listener())
  }

  function forget() {
    generation++
    clearTimer(timer)
    token = null
    askedAbout = null
    userId = null
    refreshing = null
    failure = null
    failures = 0
    retryAt = 0
  }

  function end() {
    forget()
    set({ phase: "signedOut", ...HIDDEN })
  }

  // Notes that did not fit into a full storage. They work in this tab only, and until it is closed.
  const unsaved = new Map()
  const read = (key) => unsaved.get(key) ?? storage.getItem(key)

  function write(key, value) {
    try {
      storage.setItem(key, value)
      unsaved.delete(key)
    } catch {
      unsaved.set(key, value)
    }
  }

  function remove(key) {
    unsaved.delete(key)
    storage.removeItem(key)
  }

  /** Says whose sign-out is open: enough to tell two sessions apart, but never the whole value. */
  const noteFor = (csrf) => csrf?.slice(0, 8)
  const signOutOpen = () => read(SIGN_OUT_NOTE) !== null
  const isSignedOut = (csrf) => read(SIGN_OUT_NOTE) === noteFor(csrf)
  const noteActivity = (at) => write(ACTIVITY_NOTE, String(at))

  /** Milliseconds; NaN if unknown, negative if the clock was set back. */
  const inactiveFor = () => now() - (Number(read(ACTIVITY_NOTE)) || NaN)

  function inactiveSeconds() {
    const inactive = inactiveFor()
    return inactive >= 0 ? Math.ceil(Math.min(inactive, MAX_INACTIVE) / SECOND) : MAX_INACTIVE / SECOND
  }

  function inactiveTooLong() {
    const inactive = inactiveFor()
    return !(inactive > -CLOCK_CORRECTION && inactive < MAX_INACTIVE)
  }

  const sleep = (ms) => new Promise((resolve) => setTimer(resolve, ms))

  /** Runs the task while no other tab signs in, refreshes or signs out. */
  async function exclusively(task, { evenWithoutLock = false } = {}) {
    if (!locks) return task()
    const waiting = new AbortController() // ends the waiting only, never a task that has begun
    const patience = setTimer(() => waiting.abort(), LOCK_WAIT)
    let begun = false
    try {
      return await locks.request("mmm_session", { signal: waiting.signal }, () => {
        begun = true
        clearTimer(patience)
        return task()
      })
    } catch (err) {
      if (begun) throw err
      clearTimer(patience)
      if (evenWithoutLock) return task()
      throw new ApiError(0, null)
    }
  }

  /** Signs in or refreshes. */
  async function requestTokens(path, options) {
    const askedAt = now()
    const answer = await request(path, { ...options, method: "POST" })
    if (!answer?.accessToken || !answer.user) throw new ApiError(0, null) // interrupted halfway
    return { ...answer, askedAt, answeredAt: now() }
  }

  function accept(answer) {
    if (userId !== null && userId !== answer.user.id) {
      // Somebody else signed in in another tab. Nothing of the first user may stay in memory.
      forget()
      set({ phase: "starting", ...HIDDEN })
      reload()
      return
    }
    userId = answer.user.id
    askedAbout = answer.csrf
    // Counted from the question, so never too long.
    token = { value: answer.accessToken, expiresAt: answer.askedAt + answer.expiresIn * SECOND, csrf: answer.csrf }
    // Never too short, although the server rounds down: asked too early, it would say yes once more, and
    // the data would come back for a moment.
    endsAt = answer.answeredAt + (answer.sessionEndsIn + 1) * SECOND
    refreshedAt = now()
    failure = null
    failures = 0
    retryAt = 0
    if (inactiveTooLong()) {
      // The server knows of later activity, so our note or clock is wrong. This is the least it knows of.
      noteActivity(Math.min(now(), token.expiresAt - MAX_INACTIVE))
    }
    // Outlives a refresh in the background. It goes when it is closed or when the data are hidden.
    const notice = state.phase === "signedIn" ? state.notice : null
    set({ phase: "signedIn", ...HIDDEN, user: answer.user, endsAt: warning(), notice })
    schedule()
  }

  function failed(err) {
    failure = err
    if (state.phase === "signedIn") {
      const delay = RETRY_DELAYS[Math.min(failures++, RETRY_DELAYS.length - 1)]
      retryAt = now() + Math.max(delay, (err.retryAfter ?? 0) * SECOND)
      schedule()
    } else {
      clearTimer(timer)
      set({ phase: "unreachable", ...HIDDEN, error: err })
    }
  }

  /** One refresh at a time in this tab, shared by everybody who needs it. */
  function refresh() {
    refreshing ??= exchange(generation)
    return refreshing
  }

  async function exchange(asked) {
    let answer, err
    try {
      answer = await answerToRefresh(asked)
    } catch (e) {
      err = e
    }
    if (asked !== generation) return
    refreshing = null
    if (answer) accept(answer)
    else if (err.status === 401) end()
    else failed(err)
  }

  async function answerToRefresh(asked) {
    let conflicts = 0
    let forbidden = 0
    for (;;) {
      try {
        return await exclusively(() => sendRefresh(asked))
      } catch (err) {
        if (asked !== generation) throw err
        if (err.status === 409 && ++conflicts < 3) {
          if (conflicts === 2) set({ restoring: true })
          await sleep(conflicts === 1 ? FIRST_REPEAT : SECOND_REPEAT)
        } else if (err.status !== 403 || ++forbidden === 2) {
          throw err
        }
      }
    }
  }

  async function sendRefresh(asked) {
    const csrf = readCsrf()
    // The second line behind restore() and check(), while holding the lock: another tab may have signed
    // out while this one was waiting, and after a 403 the cookie may have gone.
    if (asked !== generation || !csrf || isSignedOut(csrf)) throw new ApiError(401, null)
    const answer = await requestTokens("/api/auth/session/refresh", {
      headers: { "X-CSRF-Token": csrf },
      body: { inactiveSeconds: inactiveSeconds() },
      // If the answer to an exchanged token gets lost, the next refresh looks like a theft and ends all
      // sessions of the user. So the request survives a reload, and nothing in here ever aborts it.
      keepalive: true,
    })
    return { ...answer, csrf } // a refresh keeps the value
  }

  /** Hides everything until the server has answered. */
  function ask() {
    clearTimer(timer)
    set({ phase: "starting", ...HIDDEN })
    timer = setTimer(() => set({ slow: true }), REFRESH_IS_SLOW) // only says so: the request goes on
    return refresh()
  }

  /** For the start of the page and "Try again". */
  async function restore() {
    // Not in ask(): check() also asks when the cookie has changed, and nobody here chose that session.
    askedAbout = readCsrf()
    if (askedAbout) await ask()
    else end() // visitors without a session cause no request
  }

  const warning = () => (now() >= endsAt - WARN_AHEAD && warningClosed !== token.csrf ? endsAt : null)

  const isOver = () => inactiveTooLong() || now() >= endsAt

  function refreshIsDue() {
    const t = now()
    const inactiveAt = t - inactiveFor() + MAX_INACTIVE
    return t >= token.expiresAt - REFRESH_AHEAD
      && t >= retryAt
      && t >= refreshedAt + REFRESH_INTERVAL
      && Math.min(inactiveAt, endsAt) > token.expiresAt + WORTH_REFRESHING
  }

  /** Compares the times; called by the timer and whenever the page may have been asleep. */
  function check() {
    if (state.phase !== "signedIn") return
    const csrf = readCsrf()
    // Signed out in another tab, or the session is over. The note is compared as well: a page in the
    // back/forward cache is not told about it, and after a sign-out without network the cookie is still there.
    if (!csrf || isSignedOut(csrf)) {
      end()
      return
    }
    // Another value: somebody signed in in another tab, perhaps somebody else. If only the times say that
    // it is over, but the server has just said otherwise, asking again at once would never stop.
    const justAnswered = Math.abs(now() - refreshedAt) < REFRESH_INTERVAL
    if (csrf !== token.csrf || (isOver() && !justAnswered)) {
      ask()
      return
    }
    if (state.endsAt !== warning()) set({ endsAt: warning() })
    if (refreshIsDue()) refresh()
    schedule()
  }

  function schedule() {
    clearTimer(timer)
    const t = now()
    const next = [
      token.expiresAt - REFRESH_AHEAD,
      retryAt,
      refreshedAt + REFRESH_INTERVAL,
      t - inactiveFor() + MAX_INACTIVE,
      endsAt - WARN_AHEAD,
      endsAt,
    ].filter((at) => at > t)
    // At least once a minute, in case the clock was changed.
    timer = setTimer(check, Math.min(t + MINUTE, ...next) - t)
  }

  /** Mouse, keyboard, touch. */
  function activity() {
    const t = now()
    if (Math.abs(t - seenAt) < SECOND) return // a moving mouse sends hundreds of events
    seenAt = t
    if (state.phase !== "signedIn") return
    // Compare first, then record: the first movement after a long sleep must not hide the pause.
    if (!isOver() && !(Math.abs(inactiveFor()) < ACTIVITY_NOTE_INTERVAL)) noteActivity(t)
    check()
  }

  /** Tells the server to end the session with this CSRF value; needs the lock. Resolves with the notice. */
  async function endOnServer(csrf) {
    // Really aborted, unlike a refresh: a late answer would delete the cookies of whoever signs in next.
    const waiting = new AbortController()
    const limit = setTimer(() => waiting.abort(), LOGOUT_LIMIT)
    try {
      for (let attempt = 1; ; attempt++) {
        // The cookie has gone, or it belongs to somebody who has signed in since: nobody can tell the
        // server any more which session was meant.
        if (!csrf || readCsrf() !== csrf) {
          if (!isSignedOut(readCsrf())) remove(SIGN_OUT_NOTE) // or it can still be finished
          return "otherDevices"
        }
        try {
          await request("/api/auth/session/logout", {
            method: "POST",
            headers: { "X-CSRF-Token": csrf },
            keepalive: true, // people close the tab after signing out
            signal: waiting.signal,
          })
          remove(SIGN_OUT_NOTE)
          return null
        } catch (err) {
          if (err.status !== 403 || attempt === 2) throw err
        }
      }
    } finally {
      clearTimer(limit)
    }
  }

  /** For a note that was found: only the session it was written for is ended. Needs the lock. */
  function endNoted() {
    const csrf = readCsrf()
    return endOnServer(isSignedOut(csrf) ? csrf : null)
  }

  async function finishSignOut(task) {
    const asked = generation
    const show = (notice) => {
      if (asked === generation) set({ phase: "signedOut", ...HIDDEN, notice })
    }
    const late = setTimer(() => show("signOutPending"), LOGOUT_IS_SLOW)
    const notice = await exclusively(task, { evenWithoutLock: true }).catch(() => "signOutOpen")
    clearTimer(late)
    show(notice)
  }

  function signOut() {
    const cookie = readCsrf()
    // Not the cookie: somebody else may have signed in since, or do so while this waits for the lock.
    const csrf = askedAbout
    end()
    // The other tabs drop their data when they see the note. Not if they already belong to somebody else.
    if (csrf && (!cookie || cookie === csrf)) write(SIGN_OUT_NOTE, noteFor(csrf))
    return finishSignOut(() => endOnServer(csrf))
  }

  async function signIn(email, password) {
    let notice = null
    const answer = await exclusively(async () => {
      if (signOutOpen()) {
        // Last chance: signing in replaces the cookies. If it fails again, signing in works all the same.
        notice = await endNoted().catch(() => "signOutOpen")
        set({ notice })
      }
      const tokens = await requestTokens("/api/auth/sign-in", { body: { email, password } })
      const csrf = readCsrf()
      remove(SIGN_OUT_NOTE)
      noteActivity(now()) // also tells the other tabs that there is a new session
      return { ...tokens, csrf }
    })
    forget()
    accept(answer)
    if (notice) set({ notice: "otherDevices" }) // nobody will try again to finish that sign-out
  }

  /** A request to our API; after a 401 repeated once with a new token. */
  async function requestWithToken(path, { auth = true, ...options } = {}) {
    if (!auth) return request(path, options)
    const asked = generation
    const used = token?.value
    try {
      return await request(path, { ...options, token: used })
    } catch (err) {
      if (err.status !== 401 || !used || asked !== generation) throw err
      if (token.value === used && now() >= retryAt) await refresh()
      if (asked !== generation) throw err // signed out, or somebody else: not their request
      if (token.value === used) throw failure ?? err
      return request(path, { ...options, token: token.value })
    }
  }

  return {
    getState: () => state,
    subscribe(listener) {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },

    /** Once per page load, however often it is called. */
    start() {
      if (started) return
      started = true
      OLD_TOKENS.forEach(remove)
      if (signOutOpen()) {
        // Another tab may finish it while this one waits for the lock.
        finishSignOut(() => (signOutOpen() ? endNoted() : null))
      } else {
        restore()
      }
    },
    restore,
    signIn,
    signOut,
    request: requestWithToken,
    activity,
    check,
    closeNotice: () => set({ notice: null }),
    closeWarning() {
      warningClosed = token?.csrf ?? null
      set({ endsAt: null })
    },

    /** Another tab wrote one of the notes. */
    storageChanged(key, value) {
      unsaved.delete(key) // theirs is newer
      // The event may come late, when the note is about a session that this tab no longer belongs to.
      const ours = [askedAbout, readCsrf()].map(noteFor)
      if (key === SIGN_OUT_NOTE && ours.includes(value)) {
        if (state.phase !== "signedOut") end()
      } else {
        check()
      }
    },
  }
}
