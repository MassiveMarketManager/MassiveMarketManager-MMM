# MassiveMarketManager (MMM)

MMM is a web application for automated crypto trading. You choose a strategy and set how much it may lose. MMM then watches the market, uses machine learning to estimate where a price is going in the short term, and buys or sells for you through smart contracts on Arbitrum, Base and Optimism.

That is the goal, and we are not there yet. Today you can create an account by invitation, sign in and look at a dashboard with sample data. The models are experiments on historical data, and no trades are made.

## How it started

MMM started in August 2025. Our exams were over, Bitcoin and Ether were rising fast, and Artem had the idea for a trading bot. He wrote the first concept, the machine learning part and most of the first frontend. Nikolai joined and took over the backend, the documentation and the repository.

We were two students on summer break. Today Nikolai does most of the work, and Artem helps from time to time.

## What it is planned to do

- Collect market data from the blockchain through The Graph.
- Calculate technical indicators and predict short-term price movements.
- Open and close trades on Uniswap through smart contracts.
- Limit the risk of each strategy with fixed rules.
- Show balances, trades and strategies in a web dashboard, where the user can also change the settings.

## Technology

- Backend: Java 25, Spring Boot 4, PostgreSQL 16, Flyway, Maven, Docker Compose
- Frontend: React, Vite
- Machine learning: Python for the models, JavaScript for collecting data and backtesting
- Smart contracts: Solidity (not in this repository)
- CI: GitHub Actions

## Folders

- `backend`: REST API, accounts, database migrations and the Compose file
- `frontend`: website and dashboard
- `ml`: scripts for data, models and backtesting
- `docs`: local setup, invitations, descriptions of the database entities, diagrams and rules for the backend

## Roadmap

| Release | Planned for | What it brings |
|---|---|---|
| 0.2.0 | end of February 2027 | Security: passwords, sign-in, sessions, a log of security events. Registration by invitation. |
| 0.2.1 | end of March 2027 | Fixes and a clean-up of the database schema. |
| 0.3.0 | end of April 2027 | Account: password reset, a second factor, a mail when somebody signs in from a new device. |
| 0.4.0 | mid-June 2027 | Dashboard with real balances, bots and trades instead of sample data, updated live. |
| 0.5.0 | no date yet | Wallets: linking a wallet and protecting its keys. |
| Later | no date yet | Market data and indicators, models inside the application, trading with risk limits, an audit of the smart contracts before real money is used. |

The dates are estimates. The current state is in the [milestones](https://github.com/MassiveMarketManager/MassiveMarketManager-MMM/milestones).

## Quick start

You need Docker Engine 29.10.2 or newer with Docker Compose. `docker version --format '{{.Server.Version}}'` shows your version.

1. Clone the repository, copy `backend/env.example` to `backend/.env` and fill in every empty value. `env.example` explains how to generate each secret. There are no default credentials.
2. Start the backend with its database and a mail catcher:
   ```bash
   cd backend
   docker compose --profile dev up -d --build
   ```
3. The API is at [http://localhost:9000](http://localhost:9000). All mail of the dev backend lands in Mailpit at [http://localhost:8025](http://localhost:8025), and nothing is sent to real addresses.

More about the setup:

- [Invitations](docs/backend/invitations.md): how to create the first account
- [Local setup](docs/backend/local_setup.md): Compose, database, roles and migrations
- [Releases](docs/backend/releases.md): how the images of a release are built, checked and started
- [CONTRIBUTING.md](CONTRIBUTING.md): frontend, tests, branches and pull requests

## Security

- Report a vulnerability privately, see the [security policy](.github/SECURITY.md).
- Never commit private keys, passwords or other secrets.
- API keys, seed phrases and other sensitive settings are passed through environment variables or a secret manager.
