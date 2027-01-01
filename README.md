# Book Reading（内置直连搜书 + 本地导出 + 坚果云 WebDAV 同步）

**安装一个 APK 即可开箱即用**：手机端已内置完整书源解析引擎（OkHttp + Jsoup + Rhino）与纯 Kotlin EPUB/TXT 打包器，**无需安装 Termux，也无需后台常驻或开电脑**。下载电子书到手机 `Downloads/SoNovel` 后，可自动同步至**坚果云 WebDAV** 指定目录。

同时保留可选的外部服务模式（PC 端双引擎或 Termux `lncrawl`），在 App「本地书籍与坚果云」页签中可随时切换。

## 目录结构

- `android-app/`：原生 Android 客户端（Kotlin + ViewBinding + Jsoup + Rhino + OkHttp）
  - **默认开启手机内置直连引擎**：内置 `assets/rules/` 基础书源，直接搜书、解析章节并生成标准 EPUB / TXT
  - **书源管理与导入**：支持在 App 内导入本地 `.json`/`.json5` 文件、粘贴文本或订阅链接，支持单独开关启用/禁用及删除自定义书源
  - **应用内自动更新**：支持启动检测与手动检查 GitHub Releases 更新并直接下载安装
  - 支持下载后自动保存到手机 `Downloads/SoNovel`
  - 支持**坚果云 WebDAV** 测试连接、自动创建远端目录、下载后自动上传或本地手动上传
- `pc-server/`：可选的 PC 端双引擎聚合服务（SoNovel + `lncrawl`）
- `termux/`：可选的 Termux 按需运行脚本

## 快速开始

### 1. 直接安装手机端 App（推荐，零依赖）

1. 从 [Releases](https://github.com/kearcer/book-reading/releases) 下载最新 `BookReading-v*.apk` 安装到手机。
2. 打开 App 即可直接搜书并下载 EPUB / TXT。
3. 如需自动同步到坚果云，在「本地书籍与坚果云」页签填写坚果云账号、网页端生成的**第三方应用密码**与目标目录（如 `Books/SoNovel`）。

### 2. （可选）切换外部服务模式（Termux / PC 双引擎）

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
