!/bin/bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
HASH="$(printf '%s' "$ROOT" | shasum -a 256 | cut -c1-8)"
UID_NUM="$(id -u)"

for LABEL in "com.getjobs.workbench.${HASH}" "com.getjobs.workbench"; do
  PLIST="$HOME/Library/LaunchAgents/${LABEL}.plist"
  if [ -f "$PLIST" ]; then
    launchctl bootout "gui/${UID_NUM}" "$PLIST" >/dev/null 2>&1 || true
    rm -f "$PLIST"
  fi
done

echo "已取消 macOS 自动唤醒与在线守护。"
