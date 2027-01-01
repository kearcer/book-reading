#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PC_DIR="${PROJECT_DIR}/pc-server"
PID_FILE="${PC_DIR}/termux-server.pid"

STOPPED=0
if [ -f "${PID_FILE}" ]; then
  PID="$(cat "${PID_FILE}" 2>/dev/null || true)"
  if [ -n "${PID}" ] && kill -0 "${PID}" 2>/dev/null; then
    kill "${PID}" 2>/dev/null || true
    sleep 1
    kill -0 "${PID}" 2>/dev/null && kill -9 "${PID}" 2>/dev/null || true
    STOPPED=1
  fi
  rm -f "${PID_FILE}"
fi

if pkill -f "simple_ui.py" 2>/dev/null; then
  STOPPED=1
fi

if command -v termux-wake-unlock >/dev/null 2>&1; then
  termux-wake-unlock || true
fi

if [ "${STOPPED}" -eq 1 ]; then
  echo "[OK] 搜书服务已停止，内存与唤醒锁已完全释放。"
  command -v termux-toast >/dev/null 2>&1 && termux-toast "搜书服务已关闭（零后台占用）" || true
else
  echo "[INFO] 当前没有运行中的搜书服务。"
  command -v termux-toast >/dev/null 2>&1 && termux-toast "搜书服务未运行" || true
fi
