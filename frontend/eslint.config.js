import js from '@eslint/js'
import globals from 'globals'
import reactHooks from 'eslint-plugin-react-hooks'
import reactRefresh from 'eslint-plugin-react-refresh'
import { defineConfig, globalIgnores } from 'eslint/config'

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
])
