!/bin/bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
HASH="$(printf '%s' "$ROOT" | shasum -a 256 | cut -c1-8)"
LABEL="com.getjobs.workbench.${HASH}"
PLIST="$HOME/Library/LaunchAgents/${LABEL}.plist"
GUARD="$ROOT/服务在线守护.sh"

xml_escape() {
  local s="$1"
  s="${s//&/&amp;}"
  s="${s//</&lt;}"
  s="${s//>/&gt;}"
  printf '%s' "$s"
}

ROOT_XML="$(xml_escape "$ROOT")"
GUARD_XML="$(xml_escape "$GUARD")"

chmod +x "$ROOT/打开工作台.command" "$ROOT/停止工作台.command" "$GUARD"
mkdir -p "$HOME/Library/LaunchAgents" "$ROOT/logs"

cat > "$PLIST" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>${LABEL}</string>
  <key>ProgramArguments</key>
  <array>
    <string>/bin/bash</string>
    <string>${GUARD_XML}</string>
  </array>
  <key>WorkingDirectory</key>
  <string>${ROOT_XML}</string>
  <key>RunAtLoad</key>
  <true/>
  <key>StartInterval</key>
  <integer>300</integer>
  <key>StandardOutPath</key>
  <string>${ROOT_XML}/logs/launchd.out.log</string>
  <key>StandardErrorPath</key>
  <string>${ROOT_XML}/logs/launchd.err.log</string>
</dict>
</plist>
PLIST

UID_NUM="$(id -u)"
launchctl bootout "gui/${UID_NUM}" "$PLIST" >/dev/null 2>&1 || true
launchctl bootstrap "gui/${UID_NUM}" "$PLIST"

echo "已启用 macOS 开机登录唤醒与在线守护（LaunchAgent: ${LABEL}）。"
echo "说明：仅在未点击“停止工作台”时保活服务；实际运行时段与频次由网页中的自定义定时设置控制。"
