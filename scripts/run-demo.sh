#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home)"
  export JAVA_HOME
fi

MVN="${MVN:-mvn}"
"$MVN" -q -DskipTests package

mkdir -p logs

# 先清理上一轮进程（即使没有 pid 文件也不报错）
"$ROOT/scripts/stop-demo.sh" >/dev/null 2>&1 || true

start() {
  local name="$1"
  shift
  nohup java -jar "$@" > "logs/${name}.log" 2>&1 &
  echo $! > "logs/${name}.pid"
  echo "started ${name} (pid=$(cat "logs/${name}.pid"))"
}

start blue-a service/target/service-1.0.0.jar \
  --server.port=18181 --app.version=v1 --app.instance=blue-a --app.latency-ms=30
start blue-b service/target/service-1.0.0.jar \
  --server.port=18182 --app.version=v1 --app.instance=blue-b --app.latency-ms=30
start green-a service/target/service-1.0.0.jar \
  --server.port=18183 --app.version=v2 --app.instance=green-a --app.latency-ms=30 --app.error-rate=0.0
start alb alb/target/alb-1.0.0.jar

wait_for() {
  local name="$1"
  local url="$2"
  for _ in $(seq 1 60); do
    if curl -fsS "$url" >/dev/null 2>&1; then
      echo "ready: ${name}"
      return 0
    fi
    sleep 1
  done
  echo "timeout waiting for ${name} (${url})" >&2
  tail -40 "logs/${name}.log" >&2 || true
  exit 1
}

wait_for blue-a http://127.0.0.1:18181/health
wait_for blue-b http://127.0.0.1:18182/health
wait_for green-a http://127.0.0.1:18183/health
wait_for alb http://127.0.0.1:18100/__alb/weights

echo
echo "demo is up:"
echo "  ALB      http://127.0.0.1:18100"
echo "  blue-a   http://127.0.0.1:18181  (v1)"
echo "  blue-b   http://127.0.0.1:18182  (v1)"
echo "  green-a  http://127.0.0.1:18183  (v2)"
echo
echo "run benchmark: ./scripts/benchmark.sh"
echo "stop demo:     ./scripts/stop-demo.sh"
