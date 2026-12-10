!/bin/bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
export PATH="$ROOT/runtime/node/bin:$ROOT/runtime/node:/opt/homebrew/bin:/usr/local/bin:$PATH"
NODE_BIN=""
if [ -x "$ROOT/runtime/node/bin/node" ]; then
  NODE_BIN="$ROOT/runtime/node/bin/node"
elif command -v node >/dev/null 2>&1; then
  NODE_BIN="$(command -v node)"
fi

REGISTRY="$ROOT/logs/process.json"
PORT=9567
SVC_PID=0
if [ -n "$NODE_BIN" ] && [ -f "$ROOT/config/launcher.json" ]; then
  PORT="$("$NODE_BIN" -e 'const fs=require("fs");try{console.log(Number(JSON.parse(fs.readFileSync(process.argv[1],"utf8").replace(/^\uFEFF/,"")).port)||9567)}catch{console.log(9567)}' "$ROOT/config/launcher.json")"
fi
if [ -n "$NODE_BIN" ] && [ -f "$REGISTRY" ]; then
  SVC_PID="$("$NODE_BIN" -e 'const fs=require("fs");try{console.log(Number(JSON.parse(fs.readFileSync(process.argv[1],"utf8")).pid)||0)}catch{console.log(0)}' "$REGISTRY")"
  REG_PORT="$("$NODE_BIN" -e 'const fs=require("fs");try{console.log(Number(JSON.parse(fs.readFileSync(process.argv[1],"utf8")).port)||0)}catch{console.log(0)}' "$REGISTRY")"
  [ "$REG_PORT" -gt 0 ] && PORT="$REG_PORT"
fi

if [ "$SVC_PID" -gt 1 ] && kill -0 "$SVC_PID" 2>/dev/null; then
  if ! ps -p "$SVC_PID" -o args= 2>/dev/null | grep -Fq "$ROOT"; then
    echo "错误：进程 PID=$SVC_PID 不属于当前工作台目录，未停止其他程序。" >&2
    exit 1
  fi
fi

mkdir -p "$ROOT/config"
date -u '+%Y-%m-%dT%H:%M:%SZ' > "$ROOT/config/manual-stop.flag"

if [ "$SVC_PID" -gt 1 ] && kill -0 "$SVC_PID" 2>/dev/null; then
  curl -fsS -X POST --max-time 6 "http://127.0.0.1:${PORT}/api/v2/shutdown" >/dev/null 2>&1 || true
  for _ in $(seq 1 20); do
    kill -0 "$SVC_PID" 2>/dev/null || break
    sleep 1
  done
  if kill -0 "$SVC_PID" 2>/dev/null; then
    echo "错误：工作台（PID=$SVC_PID）仍在安全关闭中，请稍候再试，勿重复启动。" >&2
    exit 1
  fi
fi

echo "工作台已安全关闭（端口 $PORT）；后续在线守护不会自动重开，直到你再次手动打开工作台。"
