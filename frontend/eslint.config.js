import js from '@eslint/js'
import globals from 'globals'
import reactHooks from 'eslint-plugin-react-hooks'
import reactRefresh from 'eslint-plugin-react-refresh'
import { defineConfig, globalIgnores } from 'eslint/config'

// Every script on the page can read what is stored there, so no token may ever get into it.
const storageMessage = 'Tokens stay in memory. Only src/lib/browserSession.js may use the browser\'s storage.'
const storageNames = ['localStorage', 'sessionStorage', 'indexedDB', 'cookieStore']

// Through window, globalThis, self, or taken out of them: { localStorage } = window.
// The name can be written plainly, in quotes or as a template string.
const access = (names, message) => {
  const name = `/^(${names.join('|')})$/`
  return [
    `MemberExpression[property.name=${name}]`,
    `MemberExpression[property.value=${name}]`,
    `MemberExpression > TemplateLiteral.property > TemplateElement[value.raw=${name}]`,
    `ObjectPattern > Property[key.name=${name}]`,
    `ObjectPattern > Property[key.value=${name}]`,
    `ObjectPattern > Property > TemplateLiteral.key > TemplateElement[value.raw=${name}]`,
  ].map((selector) => ({ selector, message }))
}

const storageAccess = access(storageNames, storageMessage)
const cookieAccess = access(['cookie'], 'Only src/lib/browserSession.js may read cookies.')

export default defineConfig([
  globalIgnores(['dist']),
  {
    files: ['**/*.{js,jsx}'],
    extends: [
      js.configs.recommended,
      reactRefresh.configs.vite,
    ],
    // eslint-plugin-react-hooks 7 adds the React Compiler rules to its recommended config.
    // Keep the two rules of the previous recommended config until adopting them is decided.
    plugins: { 'react-hooks': reactHooks },
    languageOptions: {
      ecmaVersion: 2020,
      globals: globals.browser,
      parserOptions: {
        ecmaVersion: 'latest',
        ecmaFeatures: { jsx: true },
        sourceType: 'module',
      },
    },
    rules: {
      'react-hooks/rules-of-hooks': 'error',
      'react-hooks/exhaustive-deps': 'warn',
      'no-unused-vars': ['error', { varsIgnorePattern: '^[A-Z_]' }],
      // These files export a component together with its variants or hook (shadcn/ui pattern);
      // editing them triggers a full reload instead of fast refresh, which is acceptable.
      'react-refresh/only-export-components': ['error', {
        allowConstantExport: true,
        allowExportNames: [
          'badgeVariants', 'buttonVariants', 'toggleVariants',
          'useSidebar', 'useTheme', 'useAuth', 'ApiError',
        ],
      }],
    },
  },
  {
    files: ['src/**/*.{js,jsx}'],
    ignores: ['src/lib/browserSession.js', 'src/components/theme-provider.jsx'],
    rules: {
      'no-restricted-globals': ['error', ...storageNames.map((name) => ({ name, message: storageMessage }))],
      'no-restricted-syntax': ['error', ...storageAccess, ...cookieAccess],
    },
  },
  {
    // Remembers in a cookie whether it is open.
    files: ['src/components/ui/sidebar.jsx'],
    rules: { 'no-restricted-syntax': ['error', ...storageAccess] },
  },
  {
    files: ['test/**/*.{js,jsx}'],
    languageOptions: { globals: globals.node },
    rules: { 'react-refresh/only-export-components': 'off' }, // never loaded by the dev server
  },
])
