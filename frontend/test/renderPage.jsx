// Loaded through Vite (page.test.js), which knows JSX and "@/".
import { StrictMode } from "react"
import { renderToString } from "react-dom/server"
import { Route, Routes, StaticRouter } from "react-router-dom"
import SigninForm from "@/components/auth/SigninForm"
import ProtectedRoute from "@/components/ProtectedRoute"
import { AuthProvider } from "@/context/AuthContext"

/** What somebody would see at that address right now. */
export function renderPage(session, url) {
  return renderToString(
    <StrictMode>
      <StaticRouter location={url}>
        <AuthProvider session={session}>
          <Routes>
            <Route path="/auth/sign-in" element={<SigninForm />} />
            <Route path="/dashboard" element={<ProtectedRoute><p>the data</p></ProtectedRoute>} />
          </Routes>
        </AuthProvider>
      </StaticRouter>
    </StrictMode>
  )
}
