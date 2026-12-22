import { cn } from "@/lib/utils"
import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { Card, CardHeader, CardTitle, CardDescription, CardContent, CardFooter } from '@/components/ui/card'
import { Input } from "@/components/ui/input"
import { Label } from "@/components/ui/label"
import { Toaster } from "@/components/ui/sonner"
import { Eye, EyeOff, Loader2Icon, PartyPopper, XCircle, KeyRound, WifiOff } from "lucide-react"
import { Button } from '@/components/ui/button'

import { toast } from "sonner"
import { apiClient } from "@/lib/apiClient"
import { forgetVerificationToken, onVerificationToken, verificationToken } from "@/lib/verificationLink"

/** Answers that mean this link will never work; anything else (network, 429, 5xx) may pass. */
const LINK_PROBLEMS = new Set(["INVALID_LINK", "LINK_EXPIRED", "ALREADY_CONFIRMED"])

// Same bounds as the backend's request validation.
const MIN_PASSWORD = 15
const MAX_PASSWORD = 128

/** Counted like the backend: characters as the user sees them, not UTF-16 units. */
const passwordLength = (password) => [...password.normalize("NFC")].length

/**
 * Confirmation page of the sign-up link (#102, design D16): whoever holds the link from the
 * mailbox enters the address it was sent to and chooses the account's password. The token was
 * taken from the URL fragment before the app started (verificationLink.js).
 *
 * States: checking → form → done; problem (the link cannot be used, with the backend's code);
 * unreachable (the check failed for another reason: the link may still work, so it can be retried).
 */
export default function VerifyEmailForm() {
  const navigate = useNavigate()
  const [token, setToken] = useState(verificationToken)
  const [state, setState] = useState(token ? "checking" : "problem")
  const [problem, setProblem] = useState(token ? null : "MISSING")
  const [unreachable, setUnreachable] = useState(null)
  const [checkRun, setCheckRun] = useState(0)

  const [email, setEmail] = useState("")
  const [password1, setPassword1] = useState("")
  const [password2, setPassword2] = useState("")
  const [showPassword, setShowPassword] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [emailError, setEmailError] = useState(null)
  const [passwordError, setPasswordError] = useState(null)

  // A link opened in this tab: start over with it. Also for the same link again (clicked twice):
  // the token does not change then, so the check is re-run explicitly through checkRun.
  useEffect(() => onVerificationToken((next) => {
    setToken(next)
    setProblem(next ? null : "MISSING")
    setState(next ? "checking" : "problem")
    setEmailError(null)
    setPasswordError(null)
    setPassword1("")
    setPassword2("")
    setCheckRun((n) => n + 1)
  }), [])

  // Before asking for a password: can the link still be used? Does not use it.
  useEffect(() => {
    if (!token) return
    let cancelled = false
    apiClient.post("/api/auth/verify/check", { token }, { auth: false })
      .then(() => { if (!cancelled) setState("form") })
      .catch((e) => {
        if (cancelled) return
        if (LINK_PROBLEMS.has(e.code)) {
          setProblem(e.code)
          setState("problem")
        } else {
          setUnreachable(e.message)
          setState("unreachable")
        }
      })
    return () => { cancelled = true }
  }, [token, checkRun])

  const retryCheck = () => {
    setState("checking")
    setCheckRun((n) => n + 1)
  }

  const length = passwordLength(password1)
  const tooShort = length > 0 && length < MIN_PASSWORD
  const tooLong = length > MAX_PASSWORD
  const mismatch = password2.length > 0 && password1 !== password2
  const canSubmit = email.trim() && password1 && password2 && !tooShort && !tooLong && !mismatch && !submitting

  const handleSubmit = async (e) => {
    e.preventDefault()
    if (!canSubmit) return
    setSubmitting(true)
    setEmailError(null)
    setPasswordError(null)
    try {
      await apiClient.post("/api/auth/verify",
        { token, email: email.trim(), password: password1 }, { auth: false })
      forgetVerificationToken()
      setPassword1("")
      setPassword2("")
      setState("done")
    } catch (err) {
      if (err.code === "INVALID_LINK_OR_EMAIL") {
        setEmailError(err.message) // stays on the form; the link stops working after a few tries
      } else if (err.code === "PASSWORD_COMPROMISED") {
        setPasswordError(err.message) // stays on the form; the link still works
      } else if (LINK_PROBLEMS.has(err.code)) {
        setProblem(err.code)
        setState("problem")
      } else { // network, 429, 5xx, validation: the link may still work, stay on the form
        toast.error("Could not confirm", {
          description: err.status === 400 ? "Please check your input." : err.message,
          icon: <XCircle className="h-5 w-5 text-red-500" />,
          position: "top-center",
        })
      }
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className={cn("flex flex-col gap-6")}>
      <Toaster />
      <Card>
        <div className="flex justify-center my-2">
          {/* Theme token for the circle (light and dark theme); only the icon carries the colour. */}
          <div className="rounded-full p-4 bg-muted">
            {state === "checking" && <Loader2Icon className="h-8 w-8 text-blue-500 animate-spin" />}
            {state === "form" && <KeyRound className="h-8 w-8 text-green-500" />}
            {state === "done" && <PartyPopper className="h-8 w-8 text-green-500" />}
            {state === "problem" && <XCircle className="h-8 w-8 text-red-500" />}
            {state === "unreachable" && <WifiOff className="h-8 w-8 text-amber-600" />}
          </div>
        </div>

        {state === "checking" && (
          <CardHeader className="items-center text-center">
            <CardTitle className="text-xl">Checking your link...</CardTitle>
          </CardHeader>
        )}

        {state === "form" && (
          <>
            <CardHeader className="items-center text-center">
              <CardTitle className="text-xl">Confirm your email and choose a password</CardTitle>
              <CardDescription className="text-md">
                Enter the email address this link was sent to.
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
                    onChange={(e) => { setEmail(e.target.value); setEmailError(null) }}
                    className={cn(emailError && "border-red-500")}
                  />
                  {emailError && <p className="text-sm text-red-500">{emailError}</p>}
                </div>

                <div className="grid gap-3">
                  <Label htmlFor="password">New password</Label>
                  <div className="relative">
                    <Input
                      id="password"
                      type={showPassword ? "text" : "password"}
                      autoComplete="new-password"
                      required
                      value={password1}
                      onChange={(e) => { setPassword1(e.target.value); setPasswordError(null) }}
                      className={cn("pr-10", (tooShort || tooLong || passwordError) && "border-red-500")}
                    />
                    <button
                      type="button"
                      aria-label={showPassword ? "Hide password" : "Show password"}
                      onClick={() => setShowPassword(!showPassword)}
                      className="absolute right-3 top-1/2 -translate-y-1/2 text-muted-foreground"
                    >
                      {showPassword ? <Eye className="h-4 w-4" /> : <EyeOff className="h-4 w-4" />}
                    </button>
                  </div>
                  <p className={cn("text-sm", tooShort || tooLong ? "text-red-500" : "text-muted-foreground")}>
                    {MIN_PASSWORD} to {MAX_PASSWORD} characters. A few unrelated words work well.
                  </p>
                  {passwordError && <p className="text-sm text-red-500">{passwordError}</p>}
                </div>

                <div className="grid gap-3">
                  <Label htmlFor="confirm-password">Repeat password</Label>
                  <Input
                    id="confirm-password"
                    type={showPassword ? "text" : "password"}
                    autoComplete="new-password"
                    required
                    value={password2}
                    onChange={(e) => setPassword2(e.target.value)}
                    className={cn(mismatch && "border-red-500")}
                  />
                  {mismatch && <p className="text-sm text-red-500">The passwords do not match.</p>}
                </div>

                <Button
                  type="submit"
                  className="w-full"
                  disabled={!canSubmit}
                  style={{ backgroundColor: "var(--us-color-green)" }}
                >
                  {submitting ? <><Loader2Icon className="animate-spin" /> Confirming...</> : "Confirm and set password"}
                </Button>
              </form>
            </CardContent>
          </>
        )}

        {state === "done" && (
          <>
            <CardHeader className="items-center text-center">
              <CardTitle className="text-xl">Your account is ready!</CardTitle>
              <CardDescription className="text-md">You can sign in with your new password.</CardDescription>
            </CardHeader>
            <CardFooter className="flex justify-center pt-10">
              <Button onClick={() => navigate("/auth/sign-in", { state: { email: email.trim() } })}
                variant="outline" className="text-green-600">
                Go to Sign In
              </Button>
            </CardFooter>
          </>
        )}

        {state === "unreachable" && (
          <>
            <CardHeader className="items-center text-center">
              <CardTitle className="text-xl">Could not check your link</CardTitle>
              <CardDescription className="text-md">
                {unreachable} Your link may still work.
              </CardDescription>
            </CardHeader>
            <CardFooter className="flex justify-center pt-10">
              <Button onClick={retryCheck} variant="outline" className="text-green-600">
                Try again
              </Button>
            </CardFooter>
          </>
        )}

        {state === "problem" && <Problem code={problem} navigate={navigate} />}
      </Card>
    </div>
  )
}

const PROBLEMS = {
  MISSING: {
    title: "Open the link from your email",
    text: "This page needs the link from the confirmation email. If you reloaded the page, open the link from the email again.",
  },
  ALREADY_CONFIRMED: {
    title: "Already confirmed",
    text: "This email address is already confirmed. You can sign in.",
    signIn: true,
  },
  LINK_EXPIRED: {
    title: "This link has expired",
    text: "Sign up again with your email address to get a new link.",
  },
  INVALID_LINK: {
    title: "This link cannot be used",
    text: "Sign up again with your email address to get a new link.",
  },
}

function Problem({ code, navigate }) {
  const p = PROBLEMS[code] ?? {
    title: "Something went wrong",
    text: "Please try again later.",
  }
  return (
    <>
      <CardHeader className="items-center text-center">
        <CardTitle className="text-xl">{p.title}</CardTitle>
        <CardDescription className="text-md">{p.text}</CardDescription>
      </CardHeader>
      <CardFooter className="flex justify-center pt-10">
        {p.signIn ? (
          <Button onClick={() => navigate("/auth/sign-in")} variant="outline" className="text-green-600">
            Go to Sign In
          </Button>
        ) : (
          <Button onClick={() => navigate("/auth/sign-up")} variant="outline" className="text-green-600">
            Sign up again
          </Button>
        )}
      </CardFooter>
    </>
  )
}
