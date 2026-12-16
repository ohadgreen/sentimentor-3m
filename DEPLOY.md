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

```bash
cd /opt/sentimentor
git pull
docker compose -f docker-compose.prod.yml up -d --build handler aiworker
```

`GOOGLE_CLIENT_ID` is compiled into the frontend bundle, so after changing it rebuild `handler`.
Changing `DOMAIN` needs `up -d caddy handler` (Caddy fetches a new certificate).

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
