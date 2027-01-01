#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PC_DIR="${PROJECT_DIR}/pc-server"
PYTHON_BIN="${PC_DIR}/.venv/bin/python"
PID_FILE="${PC_DIR}/termux-server.pid"
LOG_FILE="${PC_DIR}/termux-server.log"

if [ ! -x "${PYTHON_BIN}" ]; then
  PYTHON_BIN="$(command -v python3 || command -v python)"
fi

if [ -f "${PID_FILE}" ]; then
  OLD_PID="$(cat "${PID_FILE}" 2>/dev/null || true)"
  if [ -n "${OLD_PID}" ] && kill -0 "${OLD_PID}" 2>/dev/null; then
    echo "[INFO] 搜书服务已在运行中 (PID=${OLD_PID})，地址: http://127.0.0.1:8765"
    command -v termux-toast >/dev/null 2>&1 && termux-toast "搜书服务已在运行 (127.0.0.1:8765)" || true
    exit 0
  fi
fi

# Acquire wake-lock while running so Android doesn't throttle CPU during long downloads.
if command -v termux-wake-lock >/dev/null 2>&1; then
  termux-wake-lock || true
fi

if [ "${1:-}" = "--foreground" ]; then
  cleanup() {
    command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock || true
  }
  trap cleanup EXIT INT TERM
  cd "${PC_DIR}"
  exec "${PYTHON_BIN}" -u simple_ui.py --lncrawl-only --no-browser --host 127.0.0.1 --port 8765
fi

cd "${PC_DIR}"
nohup "${PYTHON_BIN}" -u simple_ui.py --lncrawl-only --no-browser --host 127.0.0.1 --port 8765 > "${LOG_FILE}" 2>&1 &
NEW_PID=$!
echo "${NEW_PID}" > "${PID_FILE}"

sleep 1.5
if kill -0 "${NEW_PID}" 2>/dev/null; then
  echo "[READY] 搜书服务已在后台启动 (PID=${NEW_PID}) -> http://127.0.0.1:8765"
  echo "[INFO] 日志文件: ${LOG_FILE}"
  echo "[INFO] 用完后运行 stop_server.sh 或点击「关闭搜书服务」快捷方式即可释放全部内存。"
  command -v termux-toast >/dev/null 2>&1 && termux-toast "搜书服务已启动，可打开 SoNovel App 搜书" || true
else
  echo "[ERROR] 服务启动失败，请查看日志: ${LOG_FILE}"
  cat "${LOG_FILE}" || true
  rm -f "${PID_FILE}"
  command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock || true
  exit 1
fi
