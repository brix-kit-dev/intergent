#!/usr/bin/env bash
# Starts the worker role on the development database (point 20). Build engine.jar and run deploy/dev/up.sh and migrate.sh
# first.
set -euo pipefail
cd "$(dirname "$0")"

export ENGINE_DATABASE_URL=jdbc:postgresql://127.0.0.1:15432/engine
ENGINE_APP_PASSWORD=$(sed -n 's/^ENGINE_APP_PASSWORD=//p' .env)
export ENGINE_APP_PASSWORD
# The worker makes the vectors of documents (point 148). The dev pack's model for them is a stand-in, which needs no key and
# spends nothing.
export DEPLOY_REGION=dev
export ENGINE_DEFAULT_MONTHLY_BUDGET_USD="${ENGINE_DEFAULT_MONTHLY_BUDGET_USD:-100}"

exec java -jar ../../engine/app/target/engine.jar --role=worker "$@"
