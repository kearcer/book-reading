# Book Reading（聚合搜书 + 手机端按需运行 + 坚果云 WebDAV 同步）

支持两种运行方式，均配套原生 **Android 客户端**（下载到手机 `Downloads/SoNovel` 并自动同步至**坚果云 WebDAV** 指定目录）：

1. **手机 Termux 按需运行（推荐，用时开、用完关，平时零占用）**：直接在手机 Termux 中运行 `simple_ui.py --lncrawl-only`，搭配 `Termux:Widget` 桌面小组件一键启停，无需一直开电脑。
2. **PC 端局域网双引擎服务**：在电脑端同时聚合 **SoNovel** 与 **lightnovel-crawler (`lncrawl`)**，供浏览器和手机局域网连接使用。

## 目录结构

- `pc-server/`：聚合搜书与下载服务（支持 Windows 双引擎 / Termux 纯 Python `lncrawl` 模式）
  - `simple_ui.py`：统一 Web UI 与 HTTP API（支持 `--lncrawl-only`，无本地 SoNovel 时自动回退为 `lncrawl` 模式）
  - `start_ui.bat`：Windows 一键启动脚本
  - `requirements.txt`：Python 依赖（`lightnovel-crawler`）
- `termux/`：手机 Termux 一键部署与桌面快捷方式脚本
  - `install_termux.sh`：安装 Python/依赖、配置 `.venv`、生成 `~/.shortcuts` 桌面小组件脚本
  - `start_server.sh`：后台拉起本机搜书服务（`127.0.0.1:8765`）并自动申请唤醒锁
  - `stop_server.sh`：停止服务并释放唤醒锁，释放全部内存
- `android-app/`：原生 Android 客户端（Kotlin + ViewBinding + OkHttp）
  - 默认连接 `http://127.0.0.1:8765`（本机 Termux），也支持一键切换为「局域网电脑」或「模拟器」
  - 支持导出 EPUB / TXT（PC 双引擎支持 PDF / HTML）
  - 下载后自动保存到手机本地及 `Downloads/SoNovel`
  - 支持**坚果云 WebDAV** 测试连接、自动创建远端目录、下载后自动上传或本地手动上传

## 快速开始

### 方案 A：手机 Termux 按需启动（零后台占用）

1. 在手机安装 **Termux** 与 **Termux:Widget**（建议均从 F-Droid 或 GitHub Releases 安装同签名版本），并安装本仓库 Releases 中的 `BookReading-v*.apk`。
2. 打开 Termux，执行一键安装脚本：
   ```bash
   pkg update -y && pkg install -y git
   git clone https://github.com/kearcer/book-reading.git ~/book-reading
   bash ~/book-reading/termux/install_termux.sh
   ```
3. 在手机桌面添加 **Termux:Widget** 小组件，即可看到两个快捷按钮：
   - `BookReading-启动搜书服务.sh`（用时点一下，RAM 约占 50~150MB）
   - `BookReading-关闭搜书服务.sh`（下完点一下，彻底释放内存，零后台占用）
4. 打开 **SoNovel 搜书** App，直接搜书下载即可；如需下载章节数特别多的小说并切到后台，建议在系统设置中将 Termux 的省电策略设为 **「无限制」**。

### 方案 B：启动 PC 端服务（双引擎）

1. 准备 `SoNovel` 发行包解压到 `pc-server/SoNovel/`（需包含 `sonovel.exe` 与 `rules/`，可参考 `pc-server/SoNovel/config.ini.example`）。
2. 创建虚拟环境并安装依赖：
   ```bash
   cd pc-server
   python -m venv .venv
   .venv\Scripts\pip install -r requirements.txt
   ```
3. 运行：
   ```bash
   .venv\Scripts\python simple_ui.py
   ```
   服务启动后会在控制台打印本机地址（`http://127.0.0.1:8765`）与局域网地址（如 `http://192.168.x.x:8765`）。

### 2. 编译或安装 Android 客户端

- 本地编译需要 **JDK 17** 与 **Android SDK（API 30 + Build-Tools 34）**：
  ```bash
  cd android-app
  ./gradlew assembleDebug
  ```
  生成产物位于 `android-app/app/build/outputs/apk/debug/app-debug.apk`。
- 在 App 的「本地与坚果云」页签中填入：
  - **电脑端服务地址**：`http://<电脑局域网IP>:8765`（Android 模拟器填 `http://10.0.2.2:8765`）
  - **坚果云 WebDAV**：`https://dav.jianguoyun.com/dav/`、坚果云账号、网页端生成的**第三方应用密码**、目标目录（如 `Books/SoNovel`）。

### 3. CI/CD 与打 Tag 自动发版本

本仓库已配置 GitHub Actions（[`.github/workflows/ci-cd.yml`](.github/workflows/ci-cd.yml)）：

- **日常 CI（推送到 `main` 或发起 PR）**：自动检查 `pc-server` 语法与书源 JSON，并编译 Android Debug / Release APK 上传为构建产物（Artifacts）。
- **打 Tag 自动发版（推送 `v*` 标签）**：自动按 Tag 版本号编译安装版 APK 与 PC 端代码压缩包、生成 `SHA256SUMS.txt` 并发布到 GitHub Releases：
  ```bash
  git tag v1.0.0
  git push origin v1.0.0
  ```
- *(可选正式签名)*：如需用自有签名证书签名 Release APK，可在 GitHub 仓库 `Settings -> Secrets and variables -> Actions` 中配置 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`；未配置时默认回退 Debug 签名以保证 Release APK 可直接安装。
