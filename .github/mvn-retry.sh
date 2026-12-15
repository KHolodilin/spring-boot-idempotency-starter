#!/usr/bin/env bash
# Retry a Maven command when Central rate-limits a build (HTTP 429).
# Without MVN_RETRY_ONLY_429, any non-zero exit is retried (release workflow).
# With MVN_RETRY_ONLY_429=1, only a log that reports HTTP 429 is retried.
set -euo pipefail

attempt=1
max=5

while true; do
  if [ "${MVN_RETRY_ONLY_429:-}" = 1 ]; then
    log=$(mktemp)
    set +e
    "$@" 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}
    set -e
    if [ "$status" -eq 0 ]; then
      rm -f "$log"
      exit 0
    fi
    if ! grep -Eq 'status code: 429|Too Many Requests' "$log"; then
      rm -f "$log"
      exit "$status"
    fi
    rm -f "$log"
  else
    set +e
    "$@"
    status=$?
    set -e
    if [ "$status" -eq 0 ]; then
      exit 0
    fi
  fi

  if [ "$attempt" -ge "$max" ]; then
    exit "$status"
  fi
  delay=$((attempt * 30))
  echo "Maven exited ${status} (attempt ${attempt}/${max}); retrying in ${delay}s"
  sleep "$delay"
  attempt=$((attempt + 1))
done
