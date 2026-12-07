#!/usr/bin/env bash
# The eval gate (M3-13-3, A-12), in the two steps .github/workflows/eval.yml runs:
#
#   engine/evals.sh build REPOSITORY   builds the app from an empty Maven repository and reads every case, then checks
#                                      that each file it downloaded is in dependency-lock.txt with the same hash (S-8)
#   engine/evals.sh run REPOSITORY     asks every case of each real model jp's routes name, each model alone (EvalRun),
#                                      offline from that repository, so only files the lock records run beside the keys,
#                                      which EVAL_OPENAI_API_KEY and EVAL_ANTHROPIC_API_KEY hold
#
# Only the second step holds the keys. To ask the cases on your own machine, see the README's 评测 section.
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

# The keys stay in this shell; the run gets them only in base64, the way the engine reads a model key (SecretPort).
# The run asks each model of jp's routes alone (M3-9-5): OpenAI's with EVAL_OPENAI_API_KEY, Claude with
# EVAL_ANTHROPIC_API_KEY.
openai_plain=$(printf %s "${EVAL_OPENAI_API_KEY:-}" | tr -d '\r\n')
anthropic_plain=$(printf %s "${EVAL_ANTHROPIC_API_KEY:-}" | tr -d '\r\n')
export -n EVAL_OPENAI_API_KEY EVAL_ANTHROPIC_API_KEY
missing=()
[ -n "$openai_plain" ] || missing+=(EVAL_OPENAI_API_KEY)
[ -n "$anthropic_plain" ] || missing+=(EVAL_ANTHROPIC_API_KEY)
if [ "${#missing[@]}" -ne 0 ]; then
  echo "evals.sh run needs an eval key in EVAL_OPENAI_API_KEY and one in EVAL_ANTHROPIC_API_KEY, from the repository's" \
    "Actions secrets of those names. Without one: ${missing[*]}" >&2
  exit 2
fi
openai_key=$(printf %s "$openai_plain" | base64 -w0)
anthropic_key=$(printf %s "$anthropic_plain" | base64 -w0)
# GitHub masks the secrets in the log, but not their base64 forms until it is asked to.
if [ "${GITHUB_ACTIONS:-}" = true ]; then
  echo "::add-mask::$openai_key"
  echo "::add-mask::$anthropic_key"
fi

run_log=$(mktemp)
trap 'rm -f "$run_log"' EXIT
# Offline, so nothing is downloaded while the keys are here. Testcontainers' Ryuk stays off: its image is pinned by tag
# only, and each round's database stops when its round ends anyway.
status=0
ENGINE_MODEL_OPENAI_BASE_URL=https://api.openai.com/v1 ENGINE_MODEL_OPENAI_API_KEY=$openai_key \
  ENGINE_MODEL_ANTHROPIC_BASE_URL=https://api.anthropic.com ENGINE_MODEL_ANTHROPIC_API_KEY=$anthropic_key \
  TESTCONTAINERS_RYUK_DISABLED=true \
  mvn -o -B -ntp -Dmaven.repo.local="$repository" -pl app -am test \
    -Dtest=EvalRun -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$run_log" || status=$?

# The keys may reach neither the log nor the results, plain or in base64, even when the run failed. Only a count shows.
leaks=$(cat "$run_log" app/target/evals/results.jsonl 2>/dev/null \
  | LC_ALL=C grep -acF -f <(printf '%s\n' "$openai_plain" "$openai_key" "$anthropic_plain" "$anthropic_key") || true)
if [ "$leaks" != 0 ]; then
  echo "evals.sh: the run printed an eval key on ${leaks:-some} line(s). Find where, and mask it there." >&2
  exit 1
fi
exit "$status"
