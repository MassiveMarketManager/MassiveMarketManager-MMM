import { Navigate, useLocation } from "react-router-dom"
import SessionPending from "@/components/auth/SessionPending"
import SessionWarning from "@/components/auth/SessionWarning"
import { useAuth } from "@/context/AuthContext"

export default function ProtectedRoute({ children }) {
  const { isAuthenticated, loading, sessionError } = useAuth()
  const location = useLocation()

  if (loading || sessionError) {
    return (
      <div className="flex min-h-screen w-full items-center justify-center p-6">
        <SessionPending />
      </div>
    )
  }

  if (!isAuthenticated) {
    return <Navigate to="/auth/sign-in" replace state={{ from: location }} />
  }

  return (
    <>
      {children}
      <SessionWarning />
    </>
  )
}
