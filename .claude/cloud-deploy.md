# Hetzner deployment — status

The plan that used to live here has been implemented (branch `feature/hetzner-deploy`).
The runbook is now **`DEPLOY.md`** at the repo root; the files are:

- `docker-compose.prod.yml` — caddy, handler, aiworker, mongodb, activemq (only Caddy publishes 80/443)
- `deploy/Caddyfile` — HTTPS via Let's Encrypt for `$DOMAIN`, blocks `/actuator/*` publicly
- `myAppHandler/Dockerfile`, `aiWorker/Dockerfile` — multi-stage, non-root, BuildKit cache mounts
- `.dockerignore`, `.env.example`

## Corrections made relative to the original plan (2026-12-16)

| Original plan | Reality / what was done |
|---|---|
| Frontend copied from `frontend/build`, "no outDir change needed" | Vite outputs `frontend/dist`; `myAppHandler/pom.xml` now copies from `../frontend/dist` (old `build/` was stale CRA output) |
| `maven:3.9-eclipse-temurin-21-alpine` build image | Non-Alpine image: frontend-maven-plugin's Node binary needs glibc |
| `SPRING_ACTIVEMQ_BROKER_URL` | `application.yml` reads `ACTIVEMQ_BROKER_URL` |
| ActiveMQ `ACTIVEMQ_USERNAME`/`ACTIVEMQ_PASSWORD`, `/opt/activemq/data`, `:latest` | `ACTIVEMQ_CONNECTION_USER/PASSWORD` + `ACTIVEMQ_WEB_USER/PASSWORD`, `/opt/apache-activemq/data`, pinned `6.2.0` |
| `-Xmx512m` in a 512 MB container | `-XX:MaxRAMPercentage=75`, limits handler 768m / aiworker 512m |
| App served on `http://<ip>:8081` | Google Sign-In needs an HTTPS domain → Caddy reverse proxy, `DOMAIN` in `.env` |
| `infra/mongo/init.js` with `ConciseComment`/`TrendAnalysisJob` | Dropped: real collections are `concise_comments` etc., and the app auto-creates indexes |
| Mongo/ActiveMQ ports published | Not published; ActiveMQ console on `127.0.0.1:8161` (SSH tunnel) |
| Replace root `docker-compose.yml` | Kept as the local dev stack; prod is `docker-compose.prod.yml` |
| `OPENAI_CHAT_MODEL` default `gpt-4o-mini`, JWT via `openssl rand -hex` | Default `gpt-5-nano` (matches code); JWT secret is base64 (`openssl rand -base64 32`) |
| Separate `VITE_GOOGLE_CLIENT_ID` env | Single `GOOGLE_CLIENT_ID`, passed to the build as the Vite arg |
