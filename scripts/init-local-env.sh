#!/usr/bin/env sh
# Creates local secrets with owner-only permissions; refuses to overwrite .env.
set -eu
cd "$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
command -v openssl >/dev/null 2>&1 || { echo "OpenSSL is required." >&2; exit 1; }
umask 077
set -C
{
  printf 'POSTGRES_USER=payflow\n'
  printf 'POSTGRES_PASSWORD=%s\n' "$(openssl rand -base64 32)"
  printf 'JWT_SECRET=%s\n' "$(openssl rand -base64 32)"
  printf 'INTERNAL_API_KEY=%s\n' "$(openssl rand -base64 32)"
  printf 'ADMIN_EMAIL=admin@payflow.example\n'
  printf 'ADMIN_PASSWORD=%s\n' "$(openssl rand -base64 32)"
  printf 'DEMO_CUSTOMER_PASSWORD=%s\n' "$(openssl rand -base64 32)"
} > .env
printf '%s\n' 'Created .env with random local-only values. Keep it private; do not commit it.'
