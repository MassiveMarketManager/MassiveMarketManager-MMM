import { cn } from "@/lib/utils"
import { useNavigate } from 'react-router-dom'
import { Card, CardHeader, CardTitle, CardDescription, CardFooter } from '@/components/ui/card'
import { Mail } from "lucide-react"
import { Button } from '@/components/ui/button'

/** Replaces the sign-up form (#244). Always shown, whatever the backend setting is. */
export default function InvitationOnly() {
  const navigate = useNavigate()

  return (
    <div className={cn("flex flex-col gap-6")}>
      <Card>
        <div className="flex justify-center my-2">
          <div className="rounded-full p-4 bg-muted">
            <Mail className="h-8 w-8 text-green-500" />
          </div>
        </div>
        <CardHeader className="items-center text-center">
          <CardTitle className="text-xl">Registration is by invitation</CardTitle>
          <CardDescription className="text-md">
            MMM is not open to everyone yet. If you have an invitation, open the link in the email to create your account.
          </CardDescription>
        </CardHeader>
        <CardFooter className="flex justify-center pt-10">
          <Button onClick={() => navigate("/auth/sign-in")} variant="outline" className="text-green-600">
            Go to Sign In
          </Button>
        </CardFooter>
      </Card>
    </div>
  )
}
