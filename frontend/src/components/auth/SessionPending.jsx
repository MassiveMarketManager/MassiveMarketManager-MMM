import { Loader2Icon, WifiOff } from "lucide-react"
import { Button } from "@/components/ui/button"
import { Card, CardDescription, CardFooter, CardHeader, CardTitle } from "@/components/ui/card"
import { useAuth } from "@/context/AuthContext"

/** Shown instead of a page or the sign-in form while it is not known whether there is a session. */
export default function SessionPending() {
  const { restoring, slow, sessionError, restoreSession, logout } = useAuth()

  if (!sessionError) {
    return (
      <div className="flex flex-col items-center justify-center gap-4 text-muted-foreground">
        <Loader2Icon className="h-8 w-8 animate-spin" />
        <div role="status" className="text-center">
          {restoring ? <p>Restoring your session...</p> : <span className="sr-only">Loading...</span>}
          {slow && <p>This is taking longer than usual.</p>}
        </div>
        {slow && <Button onClick={logout} variant="outline">Sign out</Button>}
      </div>
    )
  }

  return (
    <Card className="w-full max-w-sm">
      <div className="flex justify-center my-2">
        <div className="rounded-full p-4 bg-muted">
          <WifiOff className="h-8 w-8 text-amber-600" />
        </div>
      </div>
      <CardHeader className="items-center text-center">
        <CardTitle className="text-xl">Could not load your account</CardTitle>
        <CardDescription className="text-md">
          {sessionError.message} We could not check whether you are still signed in.
        </CardDescription>
      </CardHeader>
      <CardFooter className="flex justify-center gap-3 pt-6">
        <Button onClick={restoreSession} variant="outline" className="text-green-600">Try again</Button>
        <Button onClick={logout} variant="ghost">Sign out</Button>
      </CardFooter>
    </Card>
  )
}
