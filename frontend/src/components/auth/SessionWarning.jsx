import { XIcon } from "lucide-react"
import { Button } from "@/components/ui/button"
import { useAuth } from "@/context/AuthContext"

function Message({ onClose, children }) {
  return (
    // An open dialog switches off the mouse for everything outside it.
    <div className="pointer-events-auto flex items-start gap-2 rounded-lg border bg-card p-4 text-sm text-foreground shadow-lg">
      <div className="flex-1">{children}</div>
      <Button onClick={onClose} variant="ghost" size="icon" aria-label="Close">
        <XIcon />
      </Button>
    </div>
  )
}

/**
 * What somebody who is working has to know about the session: that it ends soon, a fixed time after
 * signing in, and that an earlier sign-out was not confirmed.
 *
 * Lies above dialogs (z-50). The empty element stays, because screen readers only announce text that
 * appears in an existing one; aria-live is written out, because only then an open dialog does not hide it.
 */
export default function SessionWarning() {
  const { sessionEndsAt, closeWarning, signOutNotice, closeNotice } = useAuth()

  return (
    <div
      role="status"
      aria-live="polite"
      className="pointer-events-none fixed inset-x-4 bottom-4 z-[60] mx-auto flex max-w-md flex-col gap-2"
      // A click in here must neither close an open dialog nor take the focus out of it.
      onPointerDown={(e) => e.stopPropagation()}
      onMouseDown={(e) => e.preventDefault()}
    >
      {signOutNotice && (
        <Message onClose={closeNotice}>
          <p>Your last sign-out was not confirmed. Other devices may still be signed in.</p>
        </Message>
      )}
      {sessionEndsAt && (
        <Message onClose={closeWarning}>
          <p className="font-medium">
            Your session ends at{" "}
            {new Date(sessionEndsAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}.
          </p>
          <p className="text-muted-foreground">
            Please finish what you are doing. You will have to sign in again after that.
          </p>
        </Message>
      )}
    </div>
  )
}
