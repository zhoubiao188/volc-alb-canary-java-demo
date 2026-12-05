#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home)"
  export JAVA_HOME
fi

java -jar benchmark/target/benchmark-1.0.0.jar \
  --concurrency="${CONCURRENCY:-32}" \
  --result="${RESULT:-benchmark/result.md}"
