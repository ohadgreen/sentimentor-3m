#!/usr/bin/env bash
# Nightly MongoDB backup. A volume is not a backup: copy the archive off the machine.
#
# crontab -e:
#   30 3 * * * bash /opt/sentimentor/infra/backup/mongo-backup.sh >> /var/log/mongo-backup.log 2>&1
#
# Then sync BACKUP_DIR off-box, e.g. to a Hetzner Storage Box:
#   rsync -a -e "ssh -p 23" "$BACKUP_DIR"/ u123456@u123456.your-storagebox.de:sentimentor-backups/
#
# Restore:
#   docker compose -f docker-compose.prod.yml exec -T mongodb \
#     mongorestore --archive --gzip --drop -u "$MONGO_USER" -p "$MONGO_PASSWORD" --authenticationDatabase admin < backup.archive.gz
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
BACKUP_DIR="${BACKUP_DIR:-/var/backups/sentimentor}"
KEEP_DAYS="${KEEP_DAYS:-7}"

cd "$APP_DIR"
set -a; source .env; set +a
mkdir -p "$BACKUP_DIR"

FILE="$BACKUP_DIR/mongo-$(date +%Y%m%d-%H%M%S).archive.gz"
docker compose -f docker-compose.prod.yml exec -T mongodb \
  mongodump --archive --gzip --db "${MONGO_DB:-sentimentor}" \
  -u "$MONGO_USER" -p "$MONGO_PASSWORD" --authenticationDatabase admin > "$FILE"

find "$BACKUP_DIR" -name 'mongo-*.archive.gz' -mtime +"$KEEP_DAYS" -delete
echo "$(date -Is) backup written: $FILE"
