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

PORT=9567
if [ -n "$NODE_BIN" ] && [ -f "$ROOT/config/launcher.json" ]; then
  PORT="$("$NODE_BIN" -e 'const fs=require("fs");try{console.log(Number(JSON.parse(fs.readFileSync(process.argv[1],"utf8").replace(/^\uFEFF/,"")).port)||9567)}catch{console.log(9567)}' "$ROOT/config/launcher.json")"
fi

DATE_ARG="${1:-}"
QUERY=""
[ -n "$DATE_ARG" ] && QUERY="?date=${DATE_ARG}"

# Prefer built-in workbench API (requires no Python at all)
if curl -fsS --max-time 2 "http://127.0.0.1:${PORT}/api/v2/status" >/dev/null 2>&1; then
  RESP="$(curl -fsS -X POST --max-time 15 "http://127.0.0.1:${PORT}/api/v2/daily-report/save${QUERY}")"
  if [ -n "$NODE_BIN" ]; then
    "$NODE_BIN" -e 'const d=JSON.parse(process.argv[1]);console.log("日报已生成："+d.savedMarkdownPath);console.log("确认投递："+d.totalDelivered+" 份，筛选候选："+d.totalScreened+" 个");' "$RESP"
  else
    echo "$RESP"
  fi
  [ -d "$ROOT/reports" ] && open "$ROOT/reports"
  exit 0
fi

DB="$ROOT/app/data/parallel/workbench.db"
if [ ! -f "$DB" ] && [ -f "$ROOT/get_jobs/data/parallel/workbench.db" ]; then
  DB="$ROOT/get_jobs/data/parallel/workbench.db"
fi
if [ ! -f "$DB" ]; then
  echo "尚未找到投递数据库，请先启动工作台并至少运行一轮筛选。" >&2
  exit 1
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "提示：工作台当前未运行且系统未装 Python 3；请先双击“打开工作台.command”，然后在网页“每日投递日报”区域一键生成并保存。" >&2
  exit 1
fi

ARGS=("$ROOT/scripts/daily_report.py" "--database" "$DB" "--output" "$ROOT/reports")
[ -n "$DATE_ARG" ] && ARGS+=("--date" "$DATE_ARG")
PYTHONIOENCODING=utf-8 python3 "${ARGS[@]}"
[ -d "$ROOT/reports" ] && open "$ROOT/reports"
