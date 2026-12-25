import { createContext, useContext, useSyncExternalStore } from "react"
import { ApiError } from "@/lib/apiClient"
import { session as browserSession } from "@/lib/browserSession"

const AuthContext = createContext(null)

/** Only shows the state of the session; everything is decided in lib/session.js. */
export function AuthProvider({ children, session = browserSession }) {
  const state = useSyncExternalStore(session.subscribe, session.getState, session.getState)

  const value = {
    user: state.user,
    /** The server is being asked; until it has answered, neither data nor the sign-in form is shown. */
    loading: state.phase === "starting",
    /** Like loading, but it takes a few seconds longer. */
    restoring: state.restoring,
    /** Like loading, but the server has not answered for a long time. */
    slow: state.slow,
    /** The session could not be checked (ApiError); null if there is no such problem. */
    sessionError: state.error,
    /** When the session ends (milliseconds), shortly before it does; otherwise null. */
    sessionEndsAt: state.endsAt,
    closeWarning: session.closeWarning,
    /** What became of the last sign-out: "signOutPending", "signOutOpen", "otherDevices" or null. */
    signOutNotice: state.notice,
    closeNotice: session.closeNotice,
    restoreSession: session.restore,
    isAuthenticated: state.phase === "signedIn",
    login: session.signIn,
    logout: session.signOut,
  }

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth() {
  const ctx = useContext(AuthContext)
  if (!ctx) {
    throw new Error("useAuth must be used within an AuthProvider")
  }
  return ctx
}

// Re-export for convenience
export { ApiError }
