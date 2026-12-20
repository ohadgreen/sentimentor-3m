# Deploying to a Hetzner VM

The whole stack runs with Docker Compose on one small VM (2 vCPU / 4 GB is enough; on Hetzner
that is the CX22 or whatever their current equivalent is).

```
internet ──443──▶ caddy (TLS, Let's Encrypt) ──▶ handler :8081 ──▶ mongodb
                                                     │  ▲
                                                     ▼  │ JMS
                                                  activemq ◀──▶ aiworker ──▶ OpenAI
```

Only Caddy publishes ports to the internet. MongoDB, ActiveMQ and the two Spring Boot services
are reachable only on the internal Docker network. The ActiveMQ console is bound to the
server's loopback (see [ActiveMQ console](#activemq-console)).

Files involved: `docker-compose.prod.yml`, `deploy/Caddyfile`, `myAppHandler/Dockerfile`,
`aiWorker/Dockerfile`, `.dockerignore`, `.env.example`.

## Before you start

1. **A domain.** Google Sign-In only accepts HTTPS origins with a real domain name; a bare IP
   or plain `http://` will not work. Any domain or subdomain you control is fine.
2. **Google OAuth client.** In Google Cloud Console > APIs & Services > Credentials, open the
   OAuth client used by the app and add `https://<your-domain>` to *Authorized JavaScript origins*.
3. **API keys:** YouTube Data API v3 key and an OpenAI API key.

## 1. Create the server

In the Hetzner Cloud console:

- Create a server: Ubuntu 24.04, 2 vCPU / 4 GB, add your SSH key.
- Create a **Firewall** allowing inbound TCP 22, TCP 80, TCP 443 and UDP 443 only, and attach it
  to the server. (Docker bypasses `ufw`, so use the Hetzner firewall rather than `ufw`.)
- Point your domain's DNS **A record** at the server's IPv4 address (and AAAA at its IPv6, if
  you use it). Wait until `nslookup <your-domain>` returns the server's IP.

## 2. Prepare the server

```bash
ssh root@<server-ip>

# Docker Engine + Compose plugin
curl -fsSL https://get.docker.com | sh

# 2 GB swap: the first image build (Maven + Node) is memory-hungry on a 4 GB box
fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo '/swapfile none swap sw 0 0' >> /etc/fstab
```

## 3. Get the code and configure it

```bash
git clone <repo-url> /opt/sentimentor
cd /opt/sentimentor
cp .env.example .env
nano .env        # fill in every value; see the comments in the file
chmod 600 .env
```

Generate the secrets on the server:

```bash
openssl rand -base64 32                 # JWT_SECRET
openssl rand -hex 16                    # MONGO_PASSWORD / ACTIVEMQ_PASSWORD (letters+digits)
```

## 4. Build and start

```bash
docker compose -f docker-compose.prod.yml up -d --build
```

The first build is slow (Maven dependencies, Node download, `npm install`). Later builds reuse
the cache.

Check it:

```bash
docker compose -f docker-compose.prod.yml ps          # handler/aiworker should become "healthy"
docker compose -f docker-compose.prod.yml logs -f caddy   # look for "certificate obtained successfully"
```

Then open `https://<your-domain>` and sign in with Google.

Tip: `export COMPOSE_FILE=docker-compose.prod.yml` (e.g. in `~/.bashrc`) lets you drop the
`-f docker-compose.prod.yml` from every command below.

## Redeploy after code changes

Once continuous deployment (below) is set up, merging to `main` deploys automatically.
To deploy by hand, on the server:

```bash
bash /opt/sentimentor/deploy/deploy.sh
```

It updates the checkout to `origin/main`, rebuilds and restarts what changed, waits for
`handler` and `aiworker` to report healthy, and prunes old images. If the build fails, the
running containers are left as they were.

`GOOGLE_CLIENT_ID` is compiled into the frontend bundle, so after changing it in `.env` rerun the
deploy (or `docker compose -f docker-compose.prod.yml up -d --build handler`).
Changing `DOMAIN` needs `up -d caddy handler` (Caddy fetches a new certificate).

## Continuous deployment (GitHub Actions)

`.github/workflows/deploy.yml` runs on every pull request to `main` and every push to `main`:

1. **test**: `mvn -B test` (which also builds the frontend) and the frontend's `npm test`.
2. **deploy** (pushes to `main` and manual runs only): connects to the server over SSH and runs
   `deploy/deploy.sh`. A failed test skips the deploy.

The deploy job is skipped until the repository variable `DEPLOY_ENABLED` is `true`, so the
workflow is harmless before the setup below is done.

### One-time setup

**1. On the server**, make sure the checkout is on `main` and has `deploy/deploy.sh`:

```bash
cd /opt/sentimentor
git fetch origin && git checkout -f -B main origin/main
```

**2. Create a deploy key that can only run the deploy script:**

```bash
ssh-keygen -t ed25519 -N "" -C github-deploy -f /root/.ssh/github_deploy
echo "command=\"bash /opt/sentimentor/deploy/deploy.sh\",no-port-forwarding,no-X11-forwarding,no-agent-forwarding,no-pty $(cat /root/.ssh/github_deploy.pub)" >> /root/.ssh/authorized_keys
```

Whatever command a client sends with this key, the server runs the deploy script and nothing
else, so the key cannot open a shell.

**3. Print the values for the GitHub secrets:**

```bash
cat /root/.ssh/github_deploy                                              # -> DEPLOY_SSH_KEY
echo "<server-ipv4> $(cut -d' ' -f1,2 /etc/ssh/ssh_host_ed25519_key.pub)" # -> DEPLOY_KNOWN_HOSTS
```

Replace `<server-ipv4>` with the server's IPv4 address before running the second line.

**4. In GitHub** (repository > Settings > Secrets and variables > Actions):

| Kind | Name | Value |
|---|---|---|
| Secret | `DEPLOY_SSH_KEY` | the whole private key from step 3, including the `BEGIN`/`END` lines |
| Secret | `DEPLOY_HOST` | the server's IPv4 address (same one used in `DEPLOY_KNOWN_HOSTS`) |
| Secret | `DEPLOY_KNOWN_HOSTS` | the `known_hosts` line from step 3 |
| Variable | `DEPLOY_ENABLED` | `true` |

**5. Remove the private key from the server** (GitHub has the only copy now; the public key
stays in `authorized_keys`):

```bash
rm /root/.ssh/github_deploy /root/.ssh/github_deploy.pub
```

**6. Test it:** GitHub > Actions > *Test and deploy* > *Run workflow* on `main`. The deploy
step's log shows the script's output.

### Revoking or rotating the key

Delete the `github-deploy` line from `/root/.ssh/authorized_keys`. To rotate, repeat steps 2–5.

### Rolling back

Revert the bad commit on GitHub (or `git revert` locally and push); the revert deploys like any
other change.

## Logs and resources

```bash
docker compose -f docker-compose.prod.yml logs -f handler     # or aiworker, activemq, mongodb, caddy
docker stats --no-stream
free -h
```

Container logs are rotated (3 × 10 MB per service).

## ActiveMQ console

The console listens on the server's loopback only. From your machine:

```bash
ssh -L 8161:localhost:8161 root@<server-ip>
```

then open http://localhost:8161/admin and log in as `admin` with `ACTIVEMQ_PASSWORD`.
(The broker connections use `ACTIVEMQ_USER`; the console user stays `admin` because of a quirk
in the 6.2.0 image, see the comment in `docker-compose.prod.yml`.)

## MongoDB

Shell:

```bash
docker compose -f docker-compose.prod.yml exec mongodb \
  mongosh -u "$MONGO_USER" -p "$MONGO_PASSWORD" --authenticationDatabase admin sentimentdb
```

(Run `set -a; . ./.env; set +a` first so the variables are set in your shell.)

Indexes are created by the application on startup (`spring.data.mongodb.auto-index-creation`),
so there is no init script.

The root user is created only when the `mongo_data` volume is empty. Changing
`MONGO_USER`/`MONGO_PASSWORD` in `.env` later does **not** change the user in the database.

### Backup

```bash
mkdir -p /opt/backups
docker compose -f docker-compose.prod.yml exec -T mongodb \
  mongodump -u "$MONGO_USER" -p "$MONGO_PASSWORD" --authenticationDatabase admin \
  --db sentimentdb --archive --gzip > /opt/backups/sentimentdb_$(date +%Y%m%d).archive.gz
```

Restore:

```bash
docker compose -f docker-compose.prod.yml exec -T mongodb \
  mongorestore -u "$MONGO_USER" -p "$MONGO_PASSWORD" --authenticationDatabase admin \
  --archive --gzip --drop < /opt/backups/sentimentdb_YYYYMMDD.archive.gz
```

Consider also enabling Hetzner's server backups for the whole disk.

## Testing the stack locally

`DOMAIN=localhost` makes Caddy serve a self-signed certificate from its own local CA. If ports
80/443 are taken on your machine, add an override file that remaps the Caddy ports. Google
Sign-In will not work against such a local test unless `https://localhost:<port>` is an
authorized origin of the OAuth client.
