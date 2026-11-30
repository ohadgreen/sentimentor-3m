# Deploying to a single Hetzner server

Stack: `docker-compose.prod.yml` runs Caddy (HTTPS), myAppHandler (serves the React app and the API), aiWorker, MongoDB and ActiveMQ on one VM. A CX22 (2 vCPU / 4 GB) fits it; the memory limits add up to about 2.6 GB without the monitoring profile.

## 1. Server and storage (once)

1. Create the server (Ubuntu 24.04) and a **Hetzner Volume** (e.g. 20 GB) in the same location, attached to the server.
2. Create a **Hetzner Cloud Firewall** that allows only TCP 22, 80, 443 (and UDP 443). Use this rather than `ufw`: ports published by Docker bypass `ufw`'s rules.
3. Put Docker's data on the Volume, so Mongo and ActiveMQ data outlive the server. If the server dies, attach the Volume to a new one and run `docker compose up`.
   ```bash
   # Hetzner mounts the Volume at /mnt/HC_Volume_<id>
   mkdir -p /mnt/HC_Volume_<id>/docker
   mkdir -p /etc/docker
   echo '{ "data-root": "/mnt/HC_Volume_<id>/docker" }' > /etc/docker/daemon.json
   curl -fsSL https://get.docker.com | sh
   ```
4. Add swap (helps the 4 GB box during image builds):
   ```bash
   fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
   echo '/swapfile none swap sw 0 0' >> /etc/fstab
   ```
5. Point the domain's DNS A record at the server IP. In Google Cloud Console, add `https://<domain>` to the OAuth client's authorized JavaScript origins.

## 2. Deploy

```bash
git clone <repo> /opt/sentimentor && cd /opt/sentimentor
cp .env.example .env && nano .env
docker compose -f docker-compose.prod.yml up -d --build
docker compose -f docker-compose.prod.yml ps        # all services "healthy"
```

The first build is slow (Maven dependencies, Node download, frontend build); BuildKit cache mounts make later builds faster.

Redeploy after a change: `git pull && docker compose -f docker-compose.prod.yml up -d --build handler aiworker`.

## 3. Operations

| Task | Command |
|---|---|
| Logs | `docker compose -f docker-compose.prod.yml logs -f handler` |
| ActiveMQ console | `ssh -L 8161:localhost:8161 root@<server>` then http://localhost:8161 |
| Monitoring | `docker compose -f docker-compose.prod.yml --profile monitoring up -d`, then `ssh -L 3001:localhost:3001 ...` for Grafana (add Prometheus data source `http://prometheus:9090`) |
| Backups | `infra/backup/mongo-backup.sh` from cron, then copy off the machine (see the script header) |
| Memory | `docker stats --no-stream` |

## What survives what

| Failure | Result |
|---|---|
| A container crashes | `restart: unless-stopped` restarts it. Health checks gate start order (handler and worker wait for Mongo and ActiveMQ). |
| ActiveMQ restarts | Queued messages are in KahaDB on `activemq_data`. Apps reconnect through the failover transport. |
| Server reboot | Docker starts every service again; data is on the volumes. |
| Server lost | Attach the Hetzner Volume to a new server, install Docker with the same `data-root`, run `up -d`. |
| Volume lost or data corrupted | Restore Mongo from the latest off-box `mongodump`. Queued messages are lost; in-flight analyses must be re-run. |
