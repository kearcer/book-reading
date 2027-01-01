# Book Reading（聚合搜书 + 手机端下载 + 坚果云 WebDAV 同步）

将 PC 端的 **SoNovel** 与 **lightnovel-crawler (`lncrawl`)** 聚合为一个统一的局域网搜书下载服务，并配套一个原生 **Android 客户端**，支持在手机上搜书、拉取电子书到手机 `Downloads/SoNovel`，以及自动上传到**坚果云 WebDAV** 指定目录（方便 Kindle / KOReader 等设备直接同步阅读）。

## 目录结构

- `pc-server/`：PC 端聚合搜书与下载服务
  - `simple_ui.py`：统一 Web UI 与 HTTP API（默认监听 `0.0.0.0:8765`，同时支持浏览器使用与手机 App 局域网连接）
  - `start_ui.bat`：Windows 一键启动脚本
  - `requirements.txt`：Python 依赖（`lightnovel-crawler`）
- `android-app/`：原生 Android 客户端（Kotlin + ViewBinding + OkHttp）
  - 支持统一搜索（`SoNovel + lncrawl` 中文源 / 全量源）
  - 支持导出 EPUB / TXT / PDF / HTML
  - 下载后自动保存到手机本地及 `Downloads/SoNovel`
  - 支持**坚果云 WebDAV** 测试连接、自动创建远端目录、下载后自动上传或本地手动上传

## 快速开始

### 1. 启动 PC 端服务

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
