#!/usr/bin/env bash
# Starts the development database, its storage of files and the parser that reads them. The first run writes random passwords
# and keys to deploy/dev/.env, which git ignores. To start over: docker compose -f deploy/dev/compose.yaml down -v
set -euo pipefail
cd "$(dirname "$0")"

if [ ! -f .env ]; then
  umask 077
  {
    echo "POSTGRES_PASSWORD=$(openssl rand -hex 24)"
    echo "ENGINE_OWNER_PASSWORD=$(openssl rand -hex 24)"
    echo "ENGINE_APP_PASSWORD=$(openssl rand -hex 24)"
  } > .env
fi

# The session key came after the first .env files, so an older .env gets one here. An existing key stays as it is,
# because changing it would cut off the tokens already out.
if ! grep -q '^ENGINE_SESSION_KEY=' .env; then
  echo "ENGINE_SESSION_KEY=$(openssl rand -base64 32)" >> .env
fi

# The audit's master key came later still (M3-5-3), so an older .env gets one the same way. An existing key stays as it
# is, because the tenants' audit keys are wrapped by it, and another one would open none of them.
if ! grep -q '^ENGINE_AUDIT_MASTER_KEY=' .env; then
  echo "ENGINE_AUDIT_MASTER_KEY=$(openssl rand -base64 32)" >> .env
fi

# The model keys' master key came with point 53-2-1, so an older .env gets one the same way. An existing key stays as it
# is, because the applications' own model keys are sealed by it, and another one would open none of them.
if ! grep -q '^ENGINE_MODEL_KEYS_MASTER_KEY=' .env; then
  echo "ENGINE_MODEL_KEYS_MASTER_KEY=$(openssl rand -base64 32)" >> .env
fi

# The key of the storage of files came with point 170, so an older .env gets one the same way.
if ! grep -q '^ENGINE_FILES_SECRET_KEY=' .env; then
  echo "ENGINE_FILES_SECRET_KEY=$(openssl rand -hex 24)" >> .env
fi

docker compose up -d --wait --build
