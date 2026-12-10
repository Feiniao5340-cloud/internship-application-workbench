!/bin/bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
[ -f "$ROOT/config/manual-stop.flag" ] && exit 0
[ -f "$ROOT/config/launcher.json" ] || exit 0

export PATH="$ROOT/runtime/node/bin:$ROOT/runtime/node:/opt/homebrew/bin:/usr/local/bin:$PATH"
NODE_BIN=""
if [ -x "$ROOT/runtime/node/bin/node" ]; then
  NODE_BIN="$ROOT/runtime/node/bin/node"
elif command -v node >/dev/null 2>&1; then
  NODE_BIN="$(command -v node)"
fi

PORT=9567
if [ -n "$NODE_BIN" ]; then
  PORT="$("$NODE_BIN" -e 'const fs=require("fs");try{console.log(Number(JSON.parse(fs.readFileSync(process.argv[1],"utf8").replace(/^\uFEFF/,"")).port)||9567)}catch{console.log(9567)}' "$ROOT/config/launcher.json")"
fi

if curl -fsS --max-time 5 "http://127.0.0.1:${PORT}/api/v2/status" >/dev/null 2>&1; then
  exit 0
fi

mkdir -p "$ROOT/logs"
"$ROOT/打开工作台.command" --no-browser --from-guard >>"$ROOT/logs/service-guard.log" 2>&1
