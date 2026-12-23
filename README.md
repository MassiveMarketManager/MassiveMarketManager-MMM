# MassiveMarketManager - MMM

An advanced AI-driven trading system designed for decentralized finance (DeFi).  
TradingBro integrates **machine learning algorithms**, **deep learning models**, and **audited smart contracts** to enable fully automated spot trading on leading L2 networks (Arbitrum, Base, Optimism).  

The platform combines three core layers:  
- **Data & Analytics** — continuous ingestion of on-chain market data, calculation of technical indicators, and generation of trading signals.  
- **Decision & Execution** — ML/DL models for short-term market prediction, integrated with a robust risk-management engine and secure smart-contract execution.  
- **User Experience** — a modular backend powering a responsive frontend dashboard that provides transparency, performance metrics, and strategy customization.  

This architecture allows MMM to operate as a scalable, modular DeFi instrument capable of supporting multiple strategies, adapting to volatile markets, and ensuring security through strict key management and contract audits.

---

## 🔎 What It Does

- Collects and analyzes on-chain market data (via The Graph).
- Uses ML/DL models to predict short-term market movements.
- Executes trades automatically through audited smart contracts.
- Applies risk management rules to protect funds.
- Provides a web dashboard for strategy settings, monitoring, and reporting.

---

## 🛠 Tech Stack

- **Backend:** Java 21, Spring Boot 4, PostgreSQL 16 + TimescaleDB extension, Maven 3.9.x, Lombok, MapStruct, Docker Compose, JUnit 5, GitLab CI/CD / GitHub Actions
- **Frontend:** React (dashboard for monitoring & control)  
- **Smart Contracts:** Solidity (execution on Uniswap/DEX)  
- **ML/AI Core:** Python (ML/DL models, indicators)

---

## 📂 Architecture Overview

- **Data Module** — collects and stores candles, indicators.  
- **ML/AI Module** — trains and runs models for predictions.  
- **Execution Module** — places and tracks trades via Uniswap adapters.  
- **Backend API** — REST endpoints for portfolio, strategies, and reporting.  
- **Frontend Dashboard** — user interface for monitoring and control.  
- **Database** — stores users, strategies, trades, logs.

---

## 🚀 Quick Start

**Requirements:** Docker & Docker Compose  

1. Clone the repo, copy `backend/env.example` to `backend/.env` and fill in every value.
   `env.example` explains how to generate each secret; there are no default credentials.
2. Start the backend with its database, a local dev Vault and a mail catcher:
   ```bash
   cd backend
   docker compose --profile dev up -d --build
   ```
3. Access:
   - API: [http://localhost:9000](http://localhost:9000) (bound to `127.0.0.1` only)
   - Mail: every e-mail of the dev backend (e.g. an invitation) lands in Mailpit at
     [http://localhost:8025](http://localhost:8025); nothing is sent to real addresses.
     Take the `token` from the link in the mail and call `POST /api/auth/verify` with the JSON body
     `{"token": "…", "email": "…", "password": "…"}`. Never put the token into a URL: URLs end up in
     access logs.
   - Database: not published on the host; use `docker exec -it mmm_postgres psql -U <POSTGRES_USER> -d <POSTGRES_DB>`
     (asks for `POSTGRES_PASSWORD`). The application connects as `DB_APP_USER` (data access only),
     the `migrate` service as `DB_OWNER_USER`; the superuser cannot log in over the network.
   - Frontend: see [`frontend/README.md`](frontend/README.md)

Accounts are created by invitation; public sign-up is closed (for local development,
`DEV_PUBLIC_SIGN_UP=open` in `backend/.env` opens it). While the application is running, in dev or prod:

```bash
cd backend
bash ops/invitations.sh invite   # or: revoke
```

The command asks for the e-mail address and for a confirmation. Type the address there; never pass it
as an argument or through `echo`, or it stays in the history of your shell. The link in the mail is
valid for 24 hours, and an invitation can be revoked until it is used. Exit codes: 0 done, 1 failed,
2 wrong usage or address, 4 not confirmed, 5 nothing changed (the message says why).

The command only queues the mail. If the mail server does not accept it, the application tries again for
about an hour and a half; after the last attempt the invitation is void, and only the application log says
so ("Gave up sending an auth e-mail", without the address). If no mail arrives, look there and invite
again. If the log says nothing, the mail was accepted: check the address and the mail provider.

The database schema is created and changed only by Flyway migrations in
`backend/src/main/resources/db/migration`. The one-shot `migrate` service applies them and exits
before the backend starts; if a migration fails, the backend is not started (`docker compose logs
migrate` shows why). The backend itself has no DDL rights; Hibernate only validates the schema.

The database roles are created by `backend/ops/db/init` only when the data volume is empty. A local
database created before the separate roles (or before Flyway) were introduced therefore has neither
the roles nor the right table owner, and the backend cannot log in to it. There is no in-place
upgrade: recreate it once with `docker compose --profile dev down -v` (this deletes the local data),
after adding the `DB_OWNER_*` and `DB_APP_*` variables from `backend/env.example` to `backend/.env`.

The backend runs only through compose. PostgreSQL and Vault publish no host ports and Vault is
addressed as `vault:8200` on the compose network, so `./mvnw spring-boot:run` or a run from the IDE
is not supported.

---

## 🧭 Roadmap (Indicative)

- **Phase 1:** Core architecture, DB schema, Docker setup  
- **Phase 2:** Data ingestion + technical indicators  
- **Phase 3:** ML/DL research & integration  
- **Phase 4:** Trade execution with risk rules  
- **Phase 5:** Dashboard & API for monitoring  
- **Phase 6:** Security, audits, performance tuning  

---

## 👥 Team

- **Smart Contracts Developer** — Artem Zagorskyi/Nikolai Milenko - Solidity, Ethers.js/Hardhat  
- **ML/AI Engineer** - Artem Zagorskyi — market data modeling, training pipelines  
- **Backend Developer** - Nikolai Milenko — Spring Boot, API, persistence  
- **Frontend Developer** - Artem Zagorskyi/Nikolai Milenko — dashboard, UX/UI  

---

## 🔐 Security Notes

- No private keys or secrets are stored in Git.  
- API keys, seed phrases, and sensitive configs must be provided via environment variables or secret managers.  
- Smart contracts undergo audits and use trusted libraries.
