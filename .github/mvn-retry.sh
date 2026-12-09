#!/usr/bin/env bash
# Retry a Maven command when Central rate-limits a cold release build (HTTP 429).
set -euo pipefail

attempt=1
max=5
until "$@"; do
  status=$?
  if [ "$attempt" -ge "$max" ]; then
    exit "$status"
  fi
  delay=$((attempt * 30))
  echo "Maven exited ${status} (attempt ${attempt}/${max}); retrying in ${delay}s"
  sleep "$delay"
  attempt=$((attempt + 1))
done
