#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

REPO_URL="https://github.com/kearcer/book-reading.git"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Detect whether the script is executed from inside a cloned repo or via curl/standalone.
if [ -f "${SCRIPT_DIR}/../pc-server/simple_ui.py" ]; then
  PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
else
  PROJECT_DIR="${HOME}/book-reading"
  if [ -d "${PROJECT_DIR}/.git" ]; then
    echo "[INFO] 更新已有仓库: ${PROJECT_DIR}"
    git -C "${PROJECT_DIR}" pull --ff-only
  else
    echo "[INFO] 克隆仓库到: ${PROJECT_DIR}"
    pkg install -y git
    git clone "${REPO_URL}" "${PROJECT_DIR}"
  fi
fi

echo "[1/4] 更新 Termux 软件包并安装 Python 与预编译扩展..."
pkg update -y
pkg install -y python git clang make pkg-config libxml2 libxslt libjpeg-turbo zlib openssl libffi
# Optional prebuilt Termux packages greatly reduce pip build time/memory when available.
pkg install -y python-lxml python-cryptography python-pillow || true

PC_DIR="${PROJECT_DIR}/pc-server"
VENV_DIR="${PC_DIR}/.venv"

echo "[2/4] 创建虚拟环境并安装 lightnovel-crawler..."
if [ ! -d "${VENV_DIR}" ]; then
  python -m venv --system-site-packages "${VENV_DIR}"
fi
"${VENV_DIR}/bin/python" -m pip install --upgrade pip
"${VENV_DIR}/bin/pip" install -r "${PC_DIR}/requirements.txt"

echo "[3/4] 赋予启动/停止脚本执行权限..."
chmod +x "${PROJECT_DIR}/termux/start_server.sh" "${PROJECT_DIR}/termux/stop_server.sh"

echo "[4/4] 安装 Termux:Widget 桌面快捷方式 (~/.shortcuts)..."
SHORTCUT_DIR="${HOME}/.shortcuts"
mkdir -p "${SHORTCUT_DIR}"

cat > "${SHORTCUT_DIR}/BookReading-启动搜书服务.sh" <<EOF
#!/data/data/com.termux/files/usr/bin/bash
exec "${PROJECT_DIR}/termux/start_server.sh"
EOF

cat > "${SHORTCUT_DIR}/BookReading-关闭搜书服务.sh" <<EOF
#!/data/data/com.termux/files/usr/bin/bash
exec "${PROJECT_DIR}/termux/stop_server.sh"
EOF

chmod +x "${SHORTCUT_DIR}/BookReading-启动搜书服务.sh" "${SHORTCUT_DIR}/BookReading-关闭搜书服务.sh"

echo ""
echo "=================================================="
echo "安装完成！"
echo "1. 手机端服务地址默认为: http://127.0.0.1:8765"
echo "2. 在桌面添加 Termux:Widget 小组件即可一键启动/关闭服务："
echo "   - BookReading-启动搜书服务.sh"
echo "   - BookReading-关闭搜书服务.sh"
echo "3. 如需后台下载长篇小说不中断，请在系统设置中将 Termux 电池策略设为「无限制」。"
echo "=================================================="
