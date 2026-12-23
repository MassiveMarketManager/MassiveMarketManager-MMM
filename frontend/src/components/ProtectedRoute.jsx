import { Navigate, useLocation } from "react-router-dom"
import { Loader2Icon, WifiOff } from "lucide-react"
import { Button } from "@/components/ui/button"
import { Card, CardDescription, CardFooter, CardHeader, CardTitle } from "@/components/ui/card"
import { useAuth } from "@/context/AuthContext"

export default function ProtectedRoute({ children }) {
  const { isAuthenticated, loading, sessionError, restoreSession, logout } = useAuth()
  const location = useLocation()

  if (loading) {
    return (
      <div className="flex h-screen w-full items-center justify-center">
        <Loader2Icon className="h-8 w-8 animate-spin text-muted-foreground" />
      </div>
    )
  }

  if (sessionError) {
    return (
      <div className="flex min-h-screen w-full items-center justify-center p-6">
        <Card className="w-full max-w-sm">
          <div className="flex justify-center my-2">
            <div className="rounded-full p-4 bg-muted">
              <WifiOff className="h-8 w-8 text-amber-600" />
            </div>
          </div>
          <CardHeader className="items-center text-center">
            <CardTitle className="text-xl">Could not load your account</CardTitle>
            <CardDescription className="text-md">
              {sessionError.message} You have not been signed out.
            </CardDescription>
          </CardHeader>
          <CardFooter className="flex justify-center gap-3 pt-6">
            <Button onClick={restoreSession} variant="outline" className="text-green-600">Try again</Button>
            <Button onClick={logout} variant="ghost">Sign out</Button>
          </CardFooter>
        </Card>
      </div>
    )
  }

  if (!isAuthenticated) {
    return <Navigate to="/auth/sign-in" replace state={{ from: location }} />
  }

  return children
}
