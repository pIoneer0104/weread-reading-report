#!/usr/bin/env bash
set -euo pipefail

APP_DIR=/opt/reading-report
cd "$APP_DIR"

if [ ! -f ./env ]; then
  echo "缺少 $APP_DIR/env，先按 README 配置环境变量"
  exit 1
fi

set -a
# shellcheck disable=SC1091
source ./env
set +a

if [ -f app.pid ] && kill -0 "$(cat app.pid)" 2>/dev/null; then
  echo "服务已在运行，pid=$(cat app.pid)"
  exit 0
fi

nohup java -Xms256m -Xmx512m -jar app.jar >> app.log 2>&1 &
echo $! > app.pid
echo "started pid=$(cat app.pid)，日志：$APP_DIR/app.log"
