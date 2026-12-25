import { cn } from "@/lib/utils"
import { Button } from "@/components/ui/button"
import {
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
} from "@/components/ui/card"
import { Input } from "@/components/ui/input"
import { Label } from "@/components/ui/label"
import { useState } from "react"
import { Loader2Icon, Eye, EyeOff, XCircle } from "lucide-react"
import { toast } from "sonner"
import { Toaster } from "@/components/ui/sonner"
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert"
import SessionPending from "@/components/auth/SessionPending"
import { Navigate, useLocation } from "react-router-dom"
import { useAuth } from "@/context/AuthContext"

const SIGN_OUT_NOTICES = {
  signOutPending: {
    title: "Signing out is not confirmed yet",
    text: "You are signed out on this page. Waiting for the server to confirm it...",
  },
  signOutOpen: {
    title: "The server could not be reached",
    text: "You are signed out on this page, but the server does not know it yet. Signing out will be finished when you open this page again. Until then other devices may still be signed in.",
  },
  otherDevices: {
    title: "Signing out was not confirmed",
    text: "The server could not confirm your last sign-out. Other devices may still be signed in.",
  },
}

export default function SigninForm() {
  const location = useLocation()
  const { login, loading: checking, sessionError, isAuthenticated, signOutNotice } = useAuth()
  const notice = SIGN_OUT_NOTICES[signOutNotice]

  // Filled in after confirming the address (router state, never the URL).
  const [email, setEmail] = useState(location.state?.email || "")
  const [password, setPassword] = useState("")
  const [loading, setLoading] = useState(false)
  const [showPassword, setShowPassword] = useState(false)

  const handleSubmit = async (e) => {
    e.preventDefault()
    setLoading(true)

    try {
      await login(email.trim(), password)
    } catch (err) {
      toast.error("Login failed", {
        // A malformed address or a too short password is rejected by validation (400); to the
        // user it is the same as wrong credentials.
        description: err.status === 400 ? "Wrong email or password." : err.message,
        position: "top-center",
        icon: <XCircle className="h-5 w-5 text-red-500" />,
      })
    } finally {
      setLoading(false)
    }
  }

  const isValid = email && password

  // Not the form yet: the server may still know the session.
  if (checking || sessionError) return <SessionPending />

  if (isAuthenticated) {
    // Redirect to the page the user was trying to reach, or /dashboard
    return <Navigate to={location.state?.from?.pathname || "/dashboard"} replace />
  }

  return (
    <div className={cn("flex flex-col gap-6")}>
      <Toaster />
      {notice && (
        <Alert>
          <AlertTitle>{notice.title}</AlertTitle>
          <AlertDescription>{notice.text}</AlertDescription>
        </Alert>
      )}
      <Card>
        <CardHeader className="text-center">
          <CardTitle className="text-xl">Welcome back, dude! </CardTitle>
          <CardDescription>
            Enter your email and password to access your account
          </CardDescription>
        </CardHeader>
        <CardContent>
          <form onSubmit={handleSubmit} className="flex flex-col gap-6">
            
            <div className="grid gap-3">
              <Label htmlFor="email">Email</Label>
              <Input
                id="email"
                type="email"
                autoComplete="email"
                required
                value={email}
                placeholder="m@example.com"
                onChange={(e) => setEmail(e.target.value)}
              />
            </div>

            <div className="grid gap-3">
              <Label htmlFor="password">Password</Label>
              <div className="relative">
                <Input
                  id="password"
                  type={showPassword ? "text" : "password"}
                  autoComplete="current-password"
                  required
                  placeholder="password"
                  value={password}
                  className="pr-10"
                  onChange={(e) => setPassword(e.target.value)}
                />
                <button
                  type="button"
                  onClick={() => setShowPassword(!showPassword)}
                  className="absolute right-3 top-1/2 -translate-y-1/2 text-muted-foreground"
                  >
                    {showPassword ? <Eye className="h-4 w-4" /> : <EyeOff className="h-4 w-4" />}
                </button>
                </div>
            </div>

            <Button
              type="submit"
              className="w-full"
              disabled={!isValid || loading}
              style={{ backgroundColor: "var(--us-color-green)" }}
            >
              {loading ? <><Loader2Icon className="animate-spin" /> Loggin in...</> : <>Login</>}
            </Button>
            <div className="text-center text-sm">
                Accounts are created by invitation.
              </div>
          </form>
        </CardContent>
      </Card>
    </div>
  )
}
