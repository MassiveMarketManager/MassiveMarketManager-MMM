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

import { Loader2Icon, XCircle } from "lucide-react"
import { toast } from "sonner"
import { Toaster } from "@/components/ui/sonner"

import { useNavigate } from "react-router-dom"
import { apiClient } from "@/lib/apiClient"

export default function SignUpForm() {
  const [email, setEmail] = useState("")
  const [loading, setLoading] = useState(false)

  const navigate = useNavigate()

  // Sign-up takes only the address (#102). The password is chosen with the link from the mail, so
  // nobody can register someone else's address with a password of their own. The backend answers
  // the same way for every address; so does this page.
  const handleSubmit = async (e) => {
    e.preventDefault()

    const emailNorm = (email || "").trim()
    const emailRe = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

    if (!emailNorm || !emailRe.test(emailNorm)) {
      toast.error("Invalid email", {
        description: "Please enter a valid email address.",
        icon: <XCircle className="h-5 w-5 text-red-500" />,
        position: "top-center",
      })
      return
    }

    setLoading(true)
    try {
      await apiClient.post("/api/auth/sign-up", { email: emailNorm }, { auth: false })
      // The address goes in the router state, never in the URL (history, server logs).
      navigate("/auth/check-email", { state: { email: emailNorm } })
    } catch (err) {
      toast.error("Registration failed", {
        description: err.status === 400 ? "Please enter a valid email address." : err.message,
        icon: <XCircle className="h-5 w-5 text-red-500" />,
        position: "top-center",
      })
    } finally {
      setLoading(false)
    }
  }

  return (
    <div className={cn("flex flex-col gap-6")}>
      <Toaster />
      <Card>
        <CardHeader className="text-center">
          <CardTitle className="text-xl">Welcome to MMM! </CardTitle>
          <CardDescription>
            Enter your email address. We will send you a link to set your password.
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

            <Button
              type="submit"
              className="w-full"
              disabled={!email || loading}
              style={{ backgroundColor: "var(--us-color-green)" }}
            >
              {loading ? <><Loader2Icon className="animate-spin" /> Creating account...</> : "Sign Up"}
            </Button>
            <div className="text-center text-sm">
                Already have an account?{" "}
                <a href="/auth/sign-in" className="underline underline-offset-4">
                  Login
                </a>
              </div>
          </form>
        </CardContent>
      </Card>
    </div>
  )
}
