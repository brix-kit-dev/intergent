#!/usr/bin/env bash
# Runs the admin role on the development database, for example: deploy/dev/admin.sh create-tenant
# Build engine.jar and run deploy/dev/up.sh and migrate.sh first. The dev server is not a cell, so its cell code is dev.
set -euo pipefail
cd "$(dirname "$0")"

export ENGINE_DATABASE_URL=jdbc:postgresql://127.0.0.1:15432/engine
export ENGINE_CELL_CODE=dev
ENGINE_APP_PASSWORD=$(sed -n 's/^ENGINE_APP_PASSWORD=//p' .env)
export ENGINE_APP_PASSWORD
# budget and set-budget tell a tenant's month and limit as the api does (M3-6-2), so they read what api.sh gives it.
export DEPLOY_REGION=dev
export ENGINE_DEFAULT_MONTHLY_BUDGET_USD="${ENGINE_DEFAULT_MONTHLY_BUDGET_USD:-100}"
# rewrap-model-keys seals the applications' model keys again with the master key (point 53-3), so it reads both master
# keys as api.sh gives them. No other command reads them.
ENGINE_MODEL_KEYS_MASTER_KEY=$(sed -n 's/^ENGINE_MODEL_KEYS_MASTER_KEY=//p' .env)
export ENGINE_MODEL_KEYS_MASTER_KEY
ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY=$(sed -n 's/^ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY=//p' .env)
if [ -n "$ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY" ]; then
  export ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY
fi
# rewrap-audit-keys wraps the tenants' audit keys again with the audit's master key (point 73), and reads both of its master
# keys as api.sh gives them. No other command reads them.
ENGINE_AUDIT_MASTER_KEY=$(sed -n 's/^ENGINE_AUDIT_MASTER_KEY=//p' .env)
export ENGINE_AUDIT_MASTER_KEY
ENGINE_AUDIT_PREVIOUS_MASTER_KEY=$(sed -n 's/^ENGINE_AUDIT_PREVIOUS_MASTER_KEY=//p' .env)
if [ -n "$ENGINE_AUDIT_PREVIOUS_MASTER_KEY" ]; then
  export ENGINE_AUDIT_PREVIOUS_MASTER_KEY
fi

exec java -jar ../../engine/app/target/engine.jar --role=admin "$@"
