#!/usr/bin/env bash
# Starts the api role on the development database. Build engine.jar and run deploy/dev/up.sh and migrate.sh first.
set -euo pipefail
cd "$(dirname "$0")"

export ENGINE_DATABASE_URL=jdbc:postgresql://127.0.0.1:15432/engine
ENGINE_APP_PASSWORD=$(sed -n 's/^ENGINE_APP_PASSWORD=//p' .env)
export ENGINE_APP_PASSWORD
ENGINE_SESSION_KEY=$(sed -n 's/^ENGINE_SESSION_KEY=//p' .env)
export ENGINE_SESSION_KEY
# Only while a key changes: the old key, which then checks tokens but no longer signs them.
ENGINE_SESSION_PREVIOUS_KEY=$(sed -n 's/^ENGINE_SESSION_PREVIOUS_KEY=//p' .env)
if [ -n "$ENGINE_SESSION_PREVIOUS_KEY" ]; then
  export ENGINE_SESSION_PREVIOUS_KEY
fi
# Wraps each tenant's audit key, which keeps the HMACs of sensitive calls (M3-5-3).
ENGINE_AUDIT_MASTER_KEY=$(sed -n 's/^ENGINE_AUDIT_MASTER_KEY=//p' .env)
export ENGINE_AUDIT_MASTER_KEY
# Only while that master key changes (point 73): the one before it, which opens the keys it wrapped and wraps none.
ENGINE_AUDIT_PREVIOUS_MASTER_KEY=$(sed -n 's/^ENGINE_AUDIT_PREVIOUS_MASTER_KEY=//p' .env)
if [ -n "$ENGINE_AUDIT_PREVIOUS_MASTER_KEY" ]; then
  export ENGINE_AUDIT_PREVIOUS_MASTER_KEY
fi
# Seals the applications' own model keys (point 53-2-1). It must differ from the audit's.
ENGINE_MODEL_KEYS_MASTER_KEY=$(sed -n 's/^ENGINE_MODEL_KEYS_MASTER_KEY=//p' .env)
export ENGINE_MODEL_KEYS_MASTER_KEY
# Only while that master key changes (point 53-3): the one before it, which opens the keys it sealed and seals none.
ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY=$(sed -n 's/^ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY=//p' .env)
if [ -n "$ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY" ]; then
  export ENGINE_MODEL_KEYS_PREVIOUS_MASTER_KEY
fi
# The region pack the api loads. The dev server is no cell: it runs the dev pack, which is jp's with every route on the
# engine's stand-in model, so it needs no model key and spends nothing (M3-11-2).
export DEPLOY_REGION=dev
# Where the engine checks the keys that applications bring for Claude (point 53-4-2-1): the dev pack lets a tenant pay
# for Claude, so the api needs the address of its deployment, though no route of dev calls it, and no key of the
# platform's. A check asks Anthropic itself to list its models, which costs nothing. Give another address to check keys
# elsewhere, such as at a stand-in of Anthropic's API.
export ENGINE_MODEL_ANTHROPIC_BASE_URL="${ENGINE_MODEL_ANTHROPIC_BASE_URL:-https://api.anthropic.com}"
# What a tenant without a budget of its own may spend on models each month, in US dollars (M3-6-2). admin.sh gives the
# same, so that both tell the same limit. The stand-in model is free, so the dev server never spends it.
export ENGINE_DEFAULT_MONTHLY_BUDGET_USD="${ENGINE_DEFAULT_MONTHLY_BUDGET_USD:-100}"
# Where the files are that hosts upload (point 170). The engine takes every secret in Base64, and the storage takes its key as it is.
# Amazon's library signs with the name of a region, which only its own storage looks at.
export AWS_REGION=us-east-1
export ENGINE_FILES_ENDPOINT=http://127.0.0.1:18333
export ENGINE_FILES_BUCKET=engine-files
export ENGINE_FILES_ACCESS_KEY=engine
ENGINE_FILES_SECRET_KEY=$(sed -n 's/^ENGINE_FILES_SECRET_KEY=//p' .env | tr -d '\n' | base64 -w0)
export ENGINE_FILES_SECRET_KEY

exec java -jar ../../engine/app/target/engine.jar --role=api "$@"
