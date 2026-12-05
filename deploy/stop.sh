#!/usr/bin/env bash
set -euo pipefail

APP_DIR=/opt/reading-report
cd "$APP_DIR"

if [ ! -f app.pid ]; then
  echo "没有 app.pid，服务可能未启动"
  exit 0
fi

PID=$(cat app.pid)
if kill -0 "$PID" 2>/dev/null; then
  kill "$PID"
  echo "stopped pid=$PID"
else
  echo "进程 $PID 不存在"
fi
rm -f app.pid
