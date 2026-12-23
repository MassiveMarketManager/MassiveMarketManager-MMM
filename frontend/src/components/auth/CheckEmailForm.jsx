import { cn } from "@/lib/utils"
import { useEffect, useState } from 'react'
import { Card, CardHeader, CardTitle, CardDescription, CardContent,CardFooter } from '@/components/ui/card'
import { Button } from '@/components/ui/button'
import { useLocation, useNavigate } from 'react-router-dom'
import { Mail, Loader2Icon } from "lucide-react"
import { Toaster } from "@/components/ui/sonner"
import { CheckCircle2, XCircle } from "lucide-react"

import { toast } from "sonner"
import { apiClient } from "@/lib/apiClient"

/** Seconds before "Send again" can be used again. */
const RESEND_COOLDOWN = 30

export default function CheckEmailForm() {
  // From the sign-up page's router state, never from the URL. Missing after a reload or when the
  // page is opened directly: then the page shows no address and offers to sign up again.
  const email = useLocation().state?.email || ""
  const navigate = useNavigate()
  const [loading, setLoading] = useState(false)
  const [cooldown, setCooldown] = useState(0)

  useEffect(() => {
    if (cooldown <= 0) return
    const timer = setTimeout(() => setCooldown(cooldown - 1), 1000)
    return () => clearTimeout(timer)
  }, [cooldown])

  // Asking again is signing up again (#44): the backend sends a new link while fewer than two are
  // live, and earlier links keep working.
  const resend = async () => {
    setLoading(true)
    try {
      await apiClient.post("/api/auth/sign-up", { email }, { auth: false })
      makeToast("Request sent", "success")
      setCooldown(RESEND_COOLDOWN)
    } catch (e) {
      makeToast("Could not send", "error", e.message)
    } finally {
      setLoading(false)
    }
  }

  const makeToast = (message, status, description) => {
    if (status === "error") {
      toast.error(message, {
        description,
        duration: 5000,
        position: "top-center",
        icon: <XCircle className="h-5 w-5 text-red-500" />
      })
    } else {
      toast.success(message, {
        description: "A new email can take a few minutes. Links from earlier emails keep working.",
        duration: 3000,
        position: "top-center",
        icon: <CheckCircle2 className="h-5 w-5 text-green-500" />
      })
    }
  }

  return (
    <div className={cn("flex flex-col gap-6")}>
      
        <Toaster />
          <Card>
            <div className="flex justify-center my-2">
              <div className="bg-muted rounded-full p-4">
                <Mail className="h-8 w-8 text-green-500" />
              </div>
            </div>
            <CardHeader className="items-center text-center">
              <CardTitle className="text-xl pb-3">Confirm your email address</CardTitle>
              <CardDescription className="text-md flex flex-col">
                {email ? (
                  <>
                    <>If this address can be used, we sent a link to </>
                    <span className="text-md font-bold pt-2">{email}</span>
                  </>
                ) : (
                  <>If the address can be used, we sent you a link.</>
                )}
              </CardDescription>
            </CardHeader>
              <CardContent className="items-center text-center">
                <p className="text-md text-muted-foreground">
                  Open the link in the email to confirm your address <br/>and choose your password.
                  The link works for 8 hours.
                </p>
              </CardContent>

              <CardFooter className="flex flex-col justify-center pt-10">
                {email ? (
                  <Button
                    onClick={resend}
                    disabled={loading || cooldown > 0}
                    variant="outline"
                    className="text-green-600"
                  >
                    {loading ? <><Loader2Icon className="animate-spin" /> Sending...</>
                      : cooldown > 0 ? `Send again (${cooldown}s)` : "Send again"}
                  </Button>
                ) : (
                  <Button onClick={() => navigate("/auth/sign-up")} variant="outline" className="text-green-600">
                    Sign up again
                  </Button>
                )}
              </CardFooter>

          </Card>
    </div>
    
  )
}
