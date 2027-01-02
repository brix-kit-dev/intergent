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
# Where the files are that hosts upload (point 170). The engine takes every secret in Base64, and the storage takes its key as it is.
# Amazon's library signs with the name of a region, which only its own storage looks at.
export AWS_REGION=us-east-1
export ENGINE_FILES_ENDPOINT=http://127.0.0.1:18333
export ENGINE_FILES_BUCKET=engine-files
export ENGINE_FILES_ACCESS_KEY=engine
ENGINE_FILES_SECRET_KEY=$(sed -n 's/^ENGINE_FILES_SECRET_KEY=//p' .env | tr -d '\n' | base64 -w0)
export ENGINE_FILES_SECRET_KEY
# The parser that reads them (point 171). Its network leads nowhere, so it has no port on this machine, only its own address.
PARSER=$(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' aie-parser)
export ENGINE_PARSER_URL="http://$PARSER:9998"

exec java -jar ../../engine/app/target/engine.jar --role=worker "$@"
