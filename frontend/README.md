# React + Vite

This template provides a minimal setup to get React working in Vite with HMR and some ESLint rules.

Currently, two official plugins are available:

- [@vitejs/plugin-react](https://github.com/vitejs/vite-plugin-react/blob/main/packages/plugin-react) uses [Babel](https://babeljs.io/) for Fast Refresh
- [@vitejs/plugin-react-swc](https://github.com/vitejs/vite-plugin-react/blob/main/packages/plugin-react-swc) uses [SWC](https://swc.rs/) for Fast Refresh

## Local development

1. Start the backend. It has to listen on `127.0.0.1:9000`.
2. Run `npm ci` (once) and `npm run dev` in `frontend/`.
3. Open http://localhost:5173.

Requests to `/api/...` go through the Vite proxy to the backend, so the page and the API have the same origin, as in production. Leave `VITE_API_BASE_URL` empty.

`npm test` runs the tests of the session handling in Node; they need neither a browser nor the backend.

## Expanding the ESLint configuration

If you are developing a production application, we recommend using TypeScript with type-aware lint rules enabled. Check out the [TS template](https://github.com/vitejs/vite/tree/main/packages/create-vite/template-react-ts) for information on how to integrate TypeScript and [`typescript-eslint`](https://typescript-eslint.io) in your project.
