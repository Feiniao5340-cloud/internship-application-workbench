!/bin/bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
NO_BROWSER=0
FROM_GUARD=0
for arg in "$@"; do
  case "$arg" in
    --no-browser) NO_BROWSER=1 ;;
    --from-guard) FROM_GUARD=1 ;;
  esac
done

mkdir -p "$ROOT/config" "$ROOT/logs"
CONFIG_FILE="$ROOT/config/launcher.json"
STOP_MARKER="$ROOT/config/manual-stop.flag"
REGISTRY="$ROOT/logs/process.json"
LOCK_DIR="$ROOT/logs/.start.lock"

if [ "$FROM_GUARD" -eq 1 ] && [ -f "$STOP_MARKER" ]; then
  echo "用户已明确停止工作台，未自动恢复。"
  exit 0
fi
if [ "$FROM_GUARD" -eq 0 ] && [ -f "$STOP_MARKER" ]; then
  rm -f "$STOP_MARKER"
fi

# Always expose bundled Node + Homebrew/local CLI directories (critical under LaunchAgent minimal PATH)
export PATH="$ROOT/runtime/node/bin:$ROOT/runtime/node:$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:$HOME/.npm-global/bin:$PATH"

if [ -x "$ROOT/runtime/node/bin/node" ]; then
  NODE_BIN="$ROOT/runtime/node/bin/node"
elif [ -x "$ROOT/runtime/node/node" ]; then
  NODE_BIN="$ROOT/runtime/node/node"
elif command -v node >/dev/null 2>&1; then
  NODE_BIN="$(command -v node)"
else
  echo "错误：未找到 Node.js 运行时，请确认已完整解压 macOS 便携包。" >&2
  exit 1
fi

if [ ! -f "$CONFIG_FILE" ]; then
  cat > "$CONFIG_FILE" <<'JSON'
{
  "provider": "api",
  "model": "",
  "apiBase": "https://api.openai.com/v1",
  "encryptedApiKey": "",
  "cliPath": "",
  "cliArgs": "",
  "browserPath": "",
  "codexPath": "",
  "port": 9567,
  "fastMode": false
}
JSON
fi

eval "$("$NODE_BIN" -e '
const fs = require("fs");
let raw = fs.readFileSync(process.argv[1], "utf8").replace(/^\uFEFF/, "");
const cfg = raw.trim() ? JSON.parse(raw) : {};
const defs = {provider:"api", model:"", apiBase:"https://api.openai.com/v1", cliPath:"", cliArgs:"", browserPath:"", codexPath:"", port:9567, fastMode:false};
const esc = v => "'"'"'" + String(v).replace(/'\''/g, "'\''\\'\'''\''") + "'"'"'";
for (const [k, d] of Object.entries(defs)) {
  let v = cfg[k] !== undefined && cfg[k] !== null ? cfg[k] : d;
  if (typeof v === "boolean") v = v ? "true" : "false";
  console.log("CFG_" + k.toUpperCase() + "=" + esc(v));
}
' "$CONFIG_FILE")"

PORT="${CFG_PORT:-9567}"
if ! [[ "$PORT" =~ ^[0-9]+$ ]] || [ "$PORT" -lt 1024 ] || [ "$PORT" -gt 65535 ] || [ "$PORT" -eq 9527 ]; then
  echo "错误：端口配置无效（$PORT），请使用 9567 等 1024-65535 之间且非 9527 的端口。" >&2
  exit 1
fi
URL="http://127.0.0.1:${PORT}/parallel.html"

# Prevent concurrent double-clicks from spawning duplicate JVMs
if ! mkdir "$LOCK_DIR" 2>/dev/null; then
  if [ -f "$LOCK_DIR/pid" ]; then
    OLD_PID="$(cat "$LOCK_DIR/pid" 2>/dev/null || echo 0)"
    if [ "$OLD_PID" -gt 1 ] 2>/dev/null && kill -0 "$OLD_PID" 2>/dev/null; then
      echo "工作台正在启动中，请稍候…"
      exit 0
    fi
  fi
  rm -rf "$LOCK_DIR"
  mkdir "$LOCK_DIR"
fi
echo "$$" > "$LOCK_DIR/pid"
trap 'rm -rf "$LOCK_DIR"' EXIT

if curl -fsS --max-time 2 "http://127.0.0.1:${PORT}/api/v2/status" >/dev/null 2>&1; then
  if [ -f "$REGISTRY" ]; then
    REG_PID="$("$NODE_BIN" -e 'const fs=require("fs");try{console.log(JSON.parse(fs.readFileSync(process.argv[1],"utf8")).pid||0)}catch{console.log(0)}' "$REGISTRY")"
    if [ "$REG_PID" -gt 1 ] 2>/dev/null && ps -p "$REG_PID" -o args= 2>/dev/null | grep -Fq "$ROOT"; then
      echo "工作台已在运行：$URL"
      [ "$NO_BROWSER" -eq 0 ] && open "$URL"
      exit 0
    fi
  fi
  echo "错误：端口 $PORT 已被其他程序或另一个工作台实例占用，未启动第二份。" >&2
  exit 1
fi

if [ -x "$ROOT/runtime/java/bin/java" ]; then
  JAVA_BIN="$ROOT/runtime/java/bin/java"
elif command -v java >/dev/null 2>&1; then
  JAVA_BIN="$(command -v java)"
else
  echo "错误：未找到 Java 21 运行时。" >&2
  exit 1
fi

if [ -f "$ROOT/app/workbench.jar" ]; then
  JAR_FILE="$ROOT/app/workbench.jar"
  WORK_DIR="$ROOT/app"
  DRIVER_DIR="$ROOT/driver"
else
  JAR_FILE="$(ls -t "$ROOT"/get_jobs/build/libs/get_jobs-*.jar 2>/dev/null | head -n 1 || true)"
  WORK_DIR="$ROOT/get_jobs"
  DRIVER_DIR="$ROOT/get_jobs/build/patchright-driver"
fi

if [ -z "${JAR_FILE:-}" ] || [ ! -f "$JAR_FILE" ]; then
  echo "错误：未找到工作台程序包（workbench.jar）。" >&2
  exit 1
fi
if [ ! -f "$DRIVER_DIR/package/cli.js" ]; then
  echo "错误：未找到浏览器驱动目录（$DRIVER_DIR/package/cli.js）。" >&2
  exit 1
fi

if [ -f "$ROOT/release-manifest.json" ]; then
  EXPECTED_SHA="$("$NODE_BIN" -e 'const fs=require("fs");console.log(JSON.parse(fs.readFileSync(process.argv[1],"utf8")).jarSha256||"")' "$ROOT/release-manifest.json")"
  ACTUAL_SHA="$(shasum -a 256 "$JAR_FILE" | awk '{print $1}')"
  if [ -n "$EXPECTED_SHA" ] && [ "$EXPECTED_SHA" != "$ACTUAL_SHA" ]; then
    echo "错误：程序校验失败，请重新下载发布包。" >&2
    exit 1
  fi
fi

BROWSER_BIN="${CFG_BROWSERPATH:-}"
if [ -n "$BROWSER_BIN" ] && [ ! -x "$BROWSER_BIN" ]; then
  echo "错误：配置的浏览器路径不可执行：$BROWSER_BIN" >&2
  exit 1
fi
if [ -z "$BROWSER_BIN" ]; then
  for candidate in \
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" \
    "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge" \
    "/Applications/Chromium.app/Contents/MacOS/Chromium" \
    "$HOME/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"; do
    if [ -x "$candidate" ]; then
      BROWSER_BIN="$candidate"
      break
    fi
  done
fi
if [ -z "$BROWSER_BIN" ] || [ ! -x "$BROWSER_BIN" ]; then
  echo "错误：未找到 Chrome 或 Edge，请安装 Google Chrome 后重试。" >&2
  exit 1
fi

PROVIDER="${CFG_PROVIDER:-api}"
CLI_EXEC="${CFG_CLIPATH:-${CFG_CODEXPATH:-}}"
if [ -z "$CLI_EXEC" ]; then
  case "$PROVIDER" in
    antigravity) CLI_EXEC="$(command -v agy 2>/dev/null || true)" ;;
    claude)      CLI_EXEC="$(command -v claude 2>/dev/null || true)" ;;
    gemini)      CLI_EXEC="$(command -v gemini 2>/dev/null || true)" ;;
    codex)       CLI_EXEC="$(command -v codex 2>/dev/null || true)" ;;
  esac
fi

# Detect macOS system HTTP/HTTPS proxy (Clash/Surge/V2Ray etc.)
PROXY_ARG=""
if command -v scutil >/dev/null 2>&1; then
  PROXY_ARG="$(scutil --proxy 2>/dev/null | "$NODE_BIN" -e '
const fs=require("fs");
const txt=fs.readFileSync(0,"utf8");
const get=k=>{const m=txt.match(new RegExp("^\\s*"+k+"\\s*:\\s*(.+)$","m"));return m?m[1].trim():""};
if(get("HTTPSEnable")==="1" && get("HTTPSProxy") && get("HTTPSPort")) console.log("http://"+get("HTTPSProxy")+":"+get("HTTPSPort"));
else if(get("HTTPEnable")==="1" && get("HTTPProxy") && get("HTTPPort")) console.log("http://"+get("HTTPProxy")+":"+get("HTTPPort"));
' || true)"
fi
if [ -z "$PROXY_ARG" ]; then
  PROXY_ARG="${HTTPS_PROXY:-${HTTP_PROXY:-}}"
fi

API_KEY=""
if [ "$PROVIDER" = "api" ]; then
  CONFIG_DIR_NORM="$(cd "$ROOT/config" && pwd)"
  SCOPED_SVC="com.getjobs.workbench.$(printf '%s' "$CONFIG_DIR_NORM" | shasum -a 256 | cut -c1-12)"
  for SVC in "$SCOPED_SVC" "com.getjobs.workbench"; do
    if [ -z "$API_KEY" ]; then
      API_KEY="$(security find-generic-password -s "$SVC" -a api_key -w 2>/dev/null || true)"
    fi
  done
  if [ -z "$API_KEY" ] && [ -f "$ROOT/config/api.key" ]; then
    API_KEY="$(cat "$ROOT/config/api.key")"
  fi
fi

mkdir -p "$WORK_DIR/db"
STAMP="$(date '+%Y%m%d-%H%M%S')"
OUT_LOG="$ROOT/logs/service-${STAMP}.log"
ERR_LOG="$ROOT/logs/error-${STAMP}.log"

JAVA_ARGS=(
  -Dfile.encoding=UTF-8
  "-Dplaywright.cli.dir=$DRIVER_DIR"
  -jar "$JAR_FILE"
  --server.address=127.0.0.1
  "--server.port=$PORT"
  --internship.browser-enabled=false
  --internship.live-enabled=false
  --internship.sending-enabled=false
  --internship.model-enabled=false
  --internship.v2.enabled=true
  --internship.v2.protect-production-accounts=false
  --internship.v2.live-enabled=true
  --internship.v2.model-enabled=true
  --internship.v2.sending-enabled=true
  --internship.v2.notifications-enabled=true
  "--internship.browser-executable=$BROWSER_BIN"
  "--internship.model-provider=$PROVIDER"
  "--internship.model-name=${CFG_MODEL:-}"
  "--internship.codex-fast-mode=${CFG_FASTMODE:-false}"
)
if [ -n "$PROXY_ARG" ]; then
  JAVA_ARGS+=("--internship.model-proxy=$PROXY_ARG")
fi

(
  cd "$WORK_DIR"
  export PLAYWRIGHT_NODEJS_PATH="$NODE_BIN"
  export WORKBENCH_LOG_FILE="$ROOT/logs/app.log"
  export WORKBENCH_MODEL_PROVIDER="$PROVIDER"
  export WORKBENCH_API_BASE="${CFG_APIBASE:-}"
  export WORKBENCH_API_KEY="$API_KEY"
  export WORKBENCH_API_MODEL="${CFG_MODEL:-}"
  export WORKBENCH_CLI_EXECUTABLE="$CLI_EXEC"
  export WORKBENCH_CLI_ARGS="${CFG_CLIARGS:-}"
  export WORKBENCH_CLI_MODEL="${CFG_MODEL:-}"
  nohup "$JAVA_BIN" "${JAVA_ARGS[@]}" >"$OUT_LOG" 2>"$ERR_LOG" </dev/null &
  SVC_PID=$!
  "$NODE_BIN" -e '
const fs = require("fs");
fs.writeFileSync(process.argv[1], JSON.stringify({
  pid: Number(process.argv[2]),
  startedAt: new Date().toISOString(),
  root: process.argv[3],
  port: Number(process.argv[4])
}, null, 2) + "\n", "utf8");
' "$REGISTRY" "$SVC_PID" "$ROOT" "$PORT"
)

SVC_PID="$("$NODE_BIN" -e 'const fs=require("fs");console.log(JSON.parse(fs.readFileSync(process.argv[1],"utf8")).pid||0)' "$REGISTRY")"
READY=0
for _ in $(seq 1 60); do
  if curl -fsS --max-time 2 "http://127.0.0.1:${PORT}/api/v2/status" >/dev/null 2>&1; then
    READY=1
    break
  fi
  if [ "$SVC_PID" -gt 1 ] && ! kill -0 "$SVC_PID" 2>/dev/null; then
    echo "错误：工作台进程已提前退出，请查看日志：$ERR_LOG 与 $OUT_LOG" >&2
    exit 1
  fi
  sleep 1
done

if [ "$READY" -ne 1 ]; then
  echo "错误：工作台启动超时，请查看 $ROOT/logs 下的日志文件。" >&2
  exit 1
fi

echo "工作台已就绪：$URL"
[ "$NO_BROWSER" -eq 0 ] && open "$URL"
