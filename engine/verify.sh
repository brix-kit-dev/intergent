#!/usr/bin/env bash
# The whole CI check. GitHub Actions runs this file, so a pass here means a pass there.
# It builds from an empty Maven repository, checks that the build printed no key, then checks what it really downloaded.
#
#   engine/verify.sh                 run the check
#   engine/verify.sh --update-lock   also rewrite dependency-lock.txt, after a dependency change
set -euo pipefail
cd "$(dirname "$0")"

# dependency-lock.txt records what this Maven version downloads.
maven_version=3.8.7
found=$(mvn -B -v)
if [[ ! "$found" =~ Apache\ Maven\ ${maven_version}([[:space:]]|$) ]]; then
  echo "verify.sh needs Maven ${maven_version}. Found: ${found%%$'\n'*}" >&2
  exit 2
fi

# Point 91: no migration locks a table for as long as it takes to read all its rows. .squawk.toml says what counts, and
# ci.yml where this version comes from.
squawk_version=2.75.0
if [[ "$(squawk --version 2>&1)" != "squawk ${squawk_version}" ]]; then
  echo "verify.sh needs squawk ${squawk_version}, which checks the migrations." >&2
  exit 2
fi
mapfile -d '' -t migrations < <(find . -path '*/src/main/resources/db/migration/*.sql' -print0)
# Given no script, squawk finds no fault and passes.
if [[ ${#migrations[@]} == 0 ]]; then
  echo "verify.sh found no migration to check." >&2
  exit 2
fi
squawk "${migrations[@]}"

# The api runs on Java 25, and so does this check on GitHub Actions (point 96). An older Java builds the engine too, but
# waits for slow clients another way, so a pass on it says less.
java=$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p')
if [[ "$java" != 25 ]]; then
  echo "verify.sh: this is Java ${java:-unknown}, and GitHub Actions uses Java 25, so a pass here may not mean a pass there." >&2
fi

repository=$(mktemp -d)
build_log=$(mktemp)
trap 'rm -rf "$repository" "$build_log"' EXIT

# Maven Central sometimes answers 5xx or drops a connection for a moment, and Maven 3.8.7 gives up on the first 503.
# With these settings, a 408, 429, 500, 502, 503 or 504 is retried every 5 seconds, up to 10 times.
# A dropped connection is retried up to 3 times. A pooled connection is not reused after 25 seconds,
# because the runner's network cuts idle ones after about 4 minutes.
# They live here and not in .mvn, because a .mvn directory fails the build.
retries=(
  -Dmaven.wagon.http.serviceUnavailableRetryStrategy.class=standard
  -Dmaven.wagon.http.serviceUnavailableRetryStrategy.retryInterval=5000
  -Dmaven.wagon.http.serviceUnavailableRetryStrategy.maxRetries=10
  -Dmaven.wagon.http.retryHandler.count=3
  -Dmaven.wagon.httpconnectionManager.ttlSeconds=25
)
status=0
mvn -B -ntp "${retries[@]}" -Dmaven.repo.local="$repository" clean verify 2>&1 | tee "$build_log" || status=$?

# S-6 (M3-7-1): the spot checks plant personal data on its way to the log, and no log may hold it, so a find fails the
# build, even one that failed. BuildLogPlantedTest holds this line to what the spot checks plant. Each value ends in a
# class of one character, so this line, should a failing test print it, does not match itself. Only the count is shown.
planted='(090-3141-592[6]|spot\.check\.m37[1]@example\.com|4539 1488 0343 646[7]|sakura-m37[1])'
if LC_ALL=C grep -aqE "$planted" "$build_log"; then
  echo "verify.sh: the build printed planted data on $(LC_ALL=C grep -acE "$planted" "$build_log") line(s). S-6: mask it before it is written." >&2
  exit 1
fi

# No key may reach a log, not even one a test made up, because nobody reading the log can tell which is which.
# This runs even when the build failed, since a failed assertion can print a key. The shape is that of ApiKeys and
# SiteKeys, which BuildLogKeysTest checks; a key that QuietOutput masked does not match it.
key_shape='(aie_(site_)?(live|test)_[a-z0-9]{1,8}_)[0-9A-Za-z]{40}'
keys() { LC_ALL=C grep -a "$@" -E "$key_shape" "$build_log"; }
if keys -q; then
  echo "verify.sh: the build printed a key on $(keys -c) line(s). Mask it where it is printed. The first, masked:" >&2
  keys -m 5 | LC_ALL=C sed -E "s/$key_shape/\\1<masked>/g" | cut -c1-300 >&2
  exit 1
fi

# The same for the model providers' keys an application places (point 53-2-1, S-6): Anthropic's, such as
# sk-ant-api03-..., and OpenAI's, such as sk-proj-.... BuildLogKeysTest checks the shape against both providers' kinds
# of key; a key that QuietOutput masked does not match it.
model_key_shape='\b(sk-([a-z]+[0-9]*-){0,2})[A-Za-z0-9_-]{20,}'
model_keys() { LC_ALL=C grep -a "$@" -E "$model_key_shape" "$build_log"; }
if model_keys -q; then
  echo "verify.sh: the build printed a model provider's key on $(model_keys -c) line(s). Mask it where it is printed. The first, masked:" >&2
  model_keys -m 5 | LC_ALL=C sed -E "s/$model_key_shape/\\1<masked>/g" | cut -c1-300 >&2
  exit 1
fi
[ "$status" -eq 0 ] || exit "$status"

check=(java -cp guard/target/classes aie.guard.supply.SupplyCheck)
if [ "${1:-}" = "--update-lock" ]; then
  "${check[@]}" write-lock . "$repository"
fi
"${check[@]}" check . "$repository"
