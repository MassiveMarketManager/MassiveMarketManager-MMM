import { createContext, useContext, useLayoutEffect, useState, useSyncExternalStore } from "react"

const darkMode = window.matchMedia("(prefers-color-scheme: dark)")

function subscribeToSystemTheme(notify) {
  darkMode.addEventListener("change", notify)
  return () => darkMode.removeEventListener("change", notify)
}

const ThemeProviderContext = createContext({
  theme: "system",
  resolvedTheme: "light",
  setTheme: () => null,
  toggleTheme: () => null,
})

export function ThemeProvider({
  children,
  defaultTheme = "system",
  storageKey = "vite-ui-theme",
  ...props
}) {
  const [theme, setPreference] = useState(
    () => localStorage.getItem(storageKey) || defaultTheme
  )
  const systemTheme = useSyncExternalStore(subscribeToSystemTheme, () =>
    darkMode.matches ? "dark" : "light"
  )
  const resolvedTheme = theme === "system" ? systemTheme : theme

  useLayoutEffect(() => {
    const root = window.document.documentElement
    root.classList.remove("light", "dark")
    root.classList.add(resolvedTheme)
  }, [resolvedTheme])

  const setTheme = (nextTheme) => {
    localStorage.setItem(storageKey, nextTheme)
    setPreference(nextTheme)
  }

  const value = {
    theme,
    resolvedTheme,
    setTheme,
    toggleTheme: () => setTheme(resolvedTheme === "dark" ? "light" : "dark"),
  }

  return (
    <ThemeProviderContext.Provider {...props} value={value}>
      {children}
    </ThemeProviderContext.Provider>
  )
}

export function useTheme() {
  const context = useContext(ThemeProviderContext)
  if (context === undefined) {
    throw new Error("useTheme must be used within a ThemeProvider")
  }
  return context
}
