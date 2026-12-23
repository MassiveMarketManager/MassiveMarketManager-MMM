import { createContext, useContext, useEffect, useState, useCallback } from "react"
import {
  apiClient,
  setAuthTokens,
  clearAuthTokens,
  getAccessToken,
  ApiError,
} from "@/lib/apiClient"

const AuthContext = createContext(null)

export function AuthProvider({ children }) {
  const [user, setUser] = useState(null)
  const [loading, setLoading] = useState(true)
  const [sessionError, setSessionError] = useState(null)

  // Restores the session from a stored access token. Only 401 means that the token is no longer
  // valid. Anything else (no network, 429, 5xx) says nothing about it: the tokens stay, and
  // ProtectedRoute offers to try again. Otherwise a restart of the server would sign everybody out.
  const restoreSession = useCallback(async () => {
    setSessionError(null)
    const token = getAccessToken()
    if (!token) {
      setLoading(false)
      return
    }

    setLoading(true)
    try {
      const me = await apiClient.get("/api/users/me")
      if (getAccessToken() === token) setUser(me)
    } catch (err) {
      // Signed in or out in the meantime: this answer is about a token that is no longer in use.
      if (getAccessToken() !== token) return
      if (err.status === 401) {
        clearAuthTokens()
        setUser(null)
      } else {
        setSessionError(err)
      }
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    restoreSession()
  }, [restoreSession])

  const login = useCallback(async (email, password) => {
    const data = await apiClient.post(
      "/api/auth/sign-in",
      { email, password },
      { auth: false }
    )
    setAuthTokens({
      accessToken: data.accessToken,
      refreshToken: data.refreshToken,
    })
    setSessionError(null)

    // Prefer the richer /me payload, fall back to what sign-in returned
    try {
      const me = await apiClient.get("/api/users/me")
      setUser(me)
    } catch {
      setUser(data.user)
    }

    return data
  }, [])

  const logout = useCallback(() => {
    clearAuthTokens()
    setUser(null)
    setSessionError(null)
  }, [])

  const value = {
    user,
    loading,
    /** The stored session could not be checked (ApiError); null if there is no such problem. */
    sessionError,
    restoreSession,
    isAuthenticated: !!user,
    login,
    logout,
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
