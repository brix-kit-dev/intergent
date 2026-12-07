#!/usr/bin/env bash
# The eval gate (M3-13-3, A-12), in the two steps .github/workflows/eval.yml runs:
#
#   engine/evals.sh build REPOSITORY   builds the app from an empty Maven repository and reads every case, then checks
#                                      that each file it downloaded is in dependency-lock.txt with the same hash (S-8)
#   engine/evals.sh run REPOSITORY     asks every case of jp's real model (EvalRun), offline from that repository, so
#                                      only files the lock records run beside the key, which EVAL_OPENAI_API_KEY holds
#
# Only the second step holds the key. To ask the cases on your own machine, see the README's 评测 section.
set -euo pipefail
cd "$(dirname "$0")"

if [ $# -ne 2 ] || [[ ! "$1" =~ ^(build|run)$ ]]; then
  echo "Usage: engine/evals.sh build|run <Maven repository>" >&2
  exit 2
fi
repository=$2

# dependency-lock.txt records what this Maven version downloads.
maven_version=3.8.7
found=$(mvn -B -v)
if [[ ! "$found" =~ Apache\ Maven\ ${maven_version}([[:space:]]|$) ]]; then
  echo "evals.sh needs Maven ${maven_version}. Found: ${found%%$'\n'*}" >&2
  exit 2
fi

if [ "$1" = build ]; then
  mkdir -p "$repository"
  if [ -n "$(ls -A "$repository")" ]; then
    echo "evals.sh build needs an empty Maven repository, so that the check sees every file it downloads" >&2
    exit 2
  fi
  # verify.sh says why Maven needs these to ride out Maven Central's brief outages (code point 18).
  retries=(
    -Dmaven.wagon.http.serviceUnavailableRetryStrategy.class=standard
    -Dmaven.wagon.http.serviceUnavailableRetryStrategy.retryInterval=5000
    -Dmaven.wagon.http.serviceUnavailableRetryStrategy.maxRetries=10
    -Dmaven.wagon.http.retryHandler.count=3
    -Dmaven.wagon.httpconnectionManager.ttlSeconds=25
  )
  mvn -B -ntp "${retries[@]}" -Dmaven.repo.local="$repository" -pl app,guard -am test \
    -Dtest=EvalCaseTest -Dsurefire.failIfNoSpecifiedTests=false
  java -cp guard/target/classes aie.guard.supply.SupplyCheck check-downloads . "$repository"
  exit 0
fi

# The key stays in this shell; the run gets it only in base64, the way the engine reads a model key (SecretPort).
plain=$(printf %s "${EVAL_OPENAI_API_KEY:-}" | tr -d '\r\n')
export -n EVAL_OPENAI_API_KEY
if [ -z "$plain" ]; then
  echo "evals.sh run needs the eval key in EVAL_OPENAI_API_KEY, from the repository's Actions secret of that name" >&2
  exit 2
fi
key=$(printf %s "$plain" | base64 -w0)
# GitHub masks the secret in the log, but not its base64 form until it is asked to.
if [ "${GITHUB_ACTIONS:-}" = true ]; then
  echo "::add-mask::$key"
fi

run_log=$(mktemp)
trap 'rm -f "$run_log"' EXIT
# Offline, so nothing is downloaded while the key is here. Testcontainers' Ryuk stays off: its image is pinned by tag
# only, and the database stops with the test class anyway.
# jp's first fallback, Claude, gets an address where nothing listens and a key that is no key ("not-a-key" in base64):
# the api needs both to start, and a call that falls back to Claude fails at once and goes on to gpt-5.6-luna. The run
# asks Claude once M3-9-5 gives it Claude's key.
status=0
ENGINE_MODEL_OPENAI_BASE_URL=https://api.openai.com/v1 ENGINE_MODEL_OPENAI_API_KEY=$key TESTCONTAINERS_RYUK_DISABLED=true \
  ENGINE_MODEL_ANTHROPIC_BASE_URL=http://127.0.0.1:9 ENGINE_MODEL_ANTHROPIC_API_KEY=bm90LWEta2V5 \
  mvn -o -B -ntp -Dmaven.repo.local="$repository" -pl app -am test \
    -Dtest=EvalRun -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$run_log" || status=$?

# The key may reach neither the log nor the results, plain or in base64, even when the run failed. Only a count shows.
leaks=$(cat "$run_log" app/target/evals/results.jsonl 2>/dev/null \
  | LC_ALL=C grep -acF -f <(printf '%s\n%s\n' "$plain" "$key") || true)
if [ "$leaks" != 0 ]; then
  echo "evals.sh: the run printed the eval key on ${leaks:-some} line(s). Find where, and mask it there." >&2
  exit 1
fi
exit "$status"
