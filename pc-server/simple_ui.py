"""Unified local Web UI and launcher integrating SoNovel and lightnovel-crawler (lncrawl)."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
from difflib import SequenceMatcher
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import mimetypes
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import webbrowser
import zipfile

BASE_DIR = Path(__file__).resolve().parent
SONOVEL_DIR = BASE_DIR / "SoNovel"
DOWNLOADS_DIR = SONOVEL_DIR / "downloads"
CONFIG_PATH = SONOVEL_DIR / "config.ini"
EXE_PATH = SONOVEL_DIR / "sonovel.exe"
LOG_PATH = BASE_DIR / "sonovel-backend.log"

UI_HOST = "0.0.0.0"
UI_PORT = 8765

try:
    from lncrawl.commands.search.helper import perform_search as lncrawl_perform_search
    from lncrawl.context import ctx as lncrawl_ctx
    from lncrawl.enums import OutputFormat as LncrawlOutputFormat
    from lncrawl.utils.file_tools import safe_filename as lncrawl_safe_filename

    LNCRAWL_IMPORTED = True
    LNCRAWL_IMPORT_ERROR = ""
except Exception as exc:  # noqa: BLE001
    LNCRAWL_IMPORTED = False
    LNCRAWL_IMPORT_ERROR = str(exc)


class LncrawlManager:
    """Thread-safe wrapper around lncrawl initialization, search, and downloads."""

    def __init__(self) -> None:
        self._init_lock = threading.Lock()
        self._search_lock = threading.Lock()
        self._jobs_lock = threading.Lock()
        self._ready = False
        self._init_error: str | None = None
        self._total_sources = 0
        self._zh_sources = 0
        self._jobs: dict[str, dict] = {}

    def initialize(self) -> None:
        """Initialize lncrawl database and load searchable sources once."""
        if not LNCRAWL_IMPORTED:
            self._init_error = f"未加载 lncrawl（请使用 .venv 运行）: {LNCRAWL_IMPORT_ERROR}"
            return
        with self._init_lock:
            if self._ready:
                return
            try:
                lncrawl_ctx.setup()
                lncrawl_ctx.sources.ensure_load()
                sources = lncrawl_ctx.sources.list(can_search=True, include_rejected=False)
                self._total_sources = len(sources)
                self._zh_sources = sum(1 for s in sources if getattr(s, "language", "") == "zh")
                self._ready = True
                self._init_error = None
                print(
                    f"[INFO] lncrawl 已就绪：共 {self._total_sources} 个可搜索源"
                    f"（中文源 {self._zh_sources} 个）。"
                )
            except Exception as exc:  # noqa: BLE001
                self._init_error = str(exc)
                print(f"[WARN] lncrawl 初始化失败: {exc}")

    def status(self) -> dict:
        return {
            "available": LNCRAWL_IMPORTED,
            "ready": self._ready,
            "error": self._init_error,
            "totalSources": self._total_sources,
            "zhSources": self._zh_sources,
        }

    def search(self, query: str, mode: str = "zh") -> list[dict]:
        """Search lncrawl sources ('zh' or 'all') and normalize results."""
        if not LNCRAWL_IMPORTED:
            raise RuntimeError(self._init_error or "lncrawl 不可用")
        if not self._ready:
            self.initialize()
        if not self._ready:
            raise RuntimeError(self._init_error or "lncrawl 初始化失败")

        with self._search_lock:
            all_sources = lncrawl_ctx.sources.list(can_search=True, include_rejected=False)
            if mode == "zh":
                sources = [s for s in all_sources if getattr(s, "language", "") == "zh"]
                limit = 20
                concurrency = min(len(sources), 6) or 1
                timeout = 18.0
            else:
                sources = all_sources
                limit = 25
                concurrency = 20
                timeout = 30.0

            if not sources:
                return []

            results = lncrawl_perform_search(
                query=query,
                sources=sources,
                limit=limit,
                concurrency=concurrency,
                timeout=timeout,
            )

        items: list[dict] = []
        for group in results:
            title = str(getattr(group, "title", "") or "").strip()
            for novel in getattr(group, "novels", []):
                url = str(getattr(novel, "url", "") or "").strip()
                if not url:
                    continue
                host = urllib.parse.urlparse(url).netloc or "lncrawl"
                info = str(getattr(novel, "info", "") or "").strip()
                items.append(
                    {
                        "engine": "lncrawl",
                        "bookName": title,
                        "author": "-",
                        "latestChapter": info or "-",
                        "lastUpdateTime": "-",
                        "sourceName": host,
                        "url": url,
                        "raw": {"url": url, "bookName": title},
                    }
                )
        return items

    def start_download(self, url: str, fmt: str, book_name: str = "") -> str:
        """Start an asynchronous lncrawl download job and return its job ID."""
        if not LNCRAWL_IMPORTED:
            raise RuntimeError(self._init_error or "lncrawl 不可用")
        if not self._ready:
            self.initialize()
        if not self._ready:
            raise RuntimeError(self._init_error or "lncrawl 初始化失败")

        job_id = uuid.uuid4().hex[:12]
        with self._jobs_lock:
            self._jobs[job_id] = {
                "jobId": job_id,
                "status": "running",
                "message": "正在解析书籍目录...",
                "current": 0,
                "total": 0,
                "filename": None,
                "error": None,
            }

        thread = threading.Thread(
            target=self._run_download_job,
            args=(job_id, url, fmt, book_name),
            daemon=True,
        )
        thread.start()
        return job_id

    def get_job(self, job_id: str) -> dict | None:
        with self._jobs_lock:
            job = self._jobs.get(job_id)
            return dict(job) if job else None

    def _update_job(self, job_id: str, **fields: object) -> None:
        with self._jobs_lock:
            if job_id in self._jobs:
                self._jobs[job_id].update(fields)

    def _run_download_job(self, job_id: str, url: str, fmt: str, book_name: str) -> None:
        crawler = None
        try:
            user = lncrawl_ctx.users.get_admin()
            crawler = lncrawl_ctx.sources.init_crawler(url)
            can_login = getattr(crawler, "can_login", False)
            if can_login:
                login = lncrawl_ctx.site_logins.in_use(user.id, url)
                if login:
                    crawler.login(login.username, login.password)

            novel = lncrawl_ctx.crawler.fetch_novel(user.id, url, custom=crawler)
            chapters = lncrawl_ctx.chapters.list_ids(novel_id=novel.id)
            if not chapters:
                raise RuntimeError("未获取到任何章节，请换一个书源重试。")

            total = len(chapters)
            title = novel.title or book_name or "novel"
            self._update_job(
                job_id,
                message=f"《{title}》共 {total} 章，正在下载章节...",
                current=0,
                total=total,
            )

            futures = [
                crawler.taskman.submit_task(
                    lncrawl_ctx.crawler.fetch_chapter,
                    user.id,
                    chapter_id,
                    custom=crawler,
                    refresh=False,
                )
                for chapter_id in chapters
            ]

            image_ids: list[str] = []
            done_count = 0
            for future in as_completed(futures):
                try:
                    chapter = future.result()
                    if chapter:
                        image_ids.extend(lncrawl_ctx.images.list_ids(chapter_id=chapter.id))
                except Exception:  # noqa: BLE001
                    pass
                done_count += 1
                if done_count == total or done_count % 3 == 0:
                    self._update_job(
                        job_id,
                        message=f"正在下载《{title}》章节...",
                        current=done_count,
                        total=total,
                    )

            unique_images = sorted(set(image_ids))
            if unique_images:
                self._update_job(job_id, message=f"正在下载配图 ({len(unique_images)} 张)...")
                img_futures = [
                    crawler.taskman.submit_task(
                        lncrawl_ctx.crawler.fetch_image,
                        user.id,
                        img_id,
                        custom=crawler,
                        refresh=False,
                    )
                    for img_id in unique_images
                ]
                for img_f in img_futures:
                    try:
                        img_f.result()
                    except Exception:  # noqa: BLE001
                        pass

            req_fmt = (fmt or "epub").lower()
            available = {f.value for f in lncrawl_ctx.binder.available_formats}
            if req_fmt == "txt" and "txt" in available:
                target_fmt = LncrawlOutputFormat.text
            elif req_fmt in available:
                target_fmt = LncrawlOutputFormat(req_fmt)
            else:
                target_fmt = LncrawlOutputFormat.epub

            self._update_job(job_id, message=f"正在打包生成 {target_fmt.value.upper()}...")
            artifact = lncrawl_ctx.binder.make_artifact(
                novel.id,
                title,
                format=target_fmt,
                user_id=user.id,
            )
            if not artifact.is_available:
                raise RuntimeError("电子书打包失败，未生成输出文件。")

            src_file = lncrawl_ctx.files.resolve(artifact.output_file)
            DOWNLOADS_DIR.mkdir(parents=True, exist_ok=True)
            safe_title = lncrawl_safe_filename(title) or "novel"

            if target_fmt == LncrawlOutputFormat.text and src_file.suffix.lower() == ".zip":
                dest_name = f"{safe_title}.txt"
                dest_file = DOWNLOADS_DIR / dest_name
                self._merge_txt_zip(src_file, dest_file)
            else:
                dest_name = src_file.name
                dest_file = DOWNLOADS_DIR / dest_name
                shutil.copy2(src_file, dest_file)

            self._update_job(
                job_id,
                status="done",
                message=f"《{title}》下载完成",
                current=total,
                total=total,
                filename=dest_name,
            )
        except Exception as exc:  # noqa: BLE001
            self._update_job(
                job_id,
                status="error",
                message="下载失败",
                error=str(exc),
            )
        finally:
            if crawler is not None:
                try:
                    crawler.close()
                except Exception:  # noqa: BLE001
                    pass

    @staticmethod
    def _merge_txt_zip(zip_path: Path, dest_txt: Path) -> None:
        """Merge chapter txt files inside lncrawl's .txt.zip into one UTF-8 txt file."""
        parts: list[str] = []
        with zipfile.ZipFile(zip_path, "r") as zf:
            names = sorted(n for n in zf.namelist() if n.endswith(".txt"))
            for name in names:
                parts.append(zf.read(name).decode("utf-8", errors="replace").strip())
        dest_txt.write_text("\n\n".join(parts), encoding="utf-8")


LNCRAWL = LncrawlManager()


HTML_PAGE = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <title>聚合搜书下载 (SoNovel + lncrawl)</title>
  <style>
    :root {
      --bg: #f6f7fb;
      --card: #ffffff;
      --text: #1f2937;
      --muted: #6b7280;
      --border: #e5e7eb;
      --primary: #4f46e5;
      --primary-hover: #4338ca;
      --danger: #dc2626;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
      background: var(--bg);
      color: var(--text);
      line-height: 1.5;
    }
    .container {
      max-width: 1120px;
      margin: 0 auto;
      padding: 26px 16px 48px;
    }
    header {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      margin-bottom: 18px;
    }
    .title-group h1 {
      margin: 0;
      font-size: 23px;
      font-weight: 700;
      letter-spacing: -0.02em;
    }
    .title-group p {
      margin: 4px 0 0;
      font-size: 13px;
      color: var(--muted);
    }
    .badges {
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
    }
    .status-badge {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      padding: 5px 11px;
      border-radius: 999px;
      font-size: 12px;
      font-weight: 500;
      background: #ecfdf5;
      color: #065f46;
      border: 1px solid #a7f3d0;
    }
    .status-badge.offline {
      background: #fef2f2;
      color: #991b1b;
      border-color: #fecaca;
    }
    .card {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 12px;
      padding: 18px;
      box-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
      margin-bottom: 18px;
    }
    .search-bar {
      display: flex;
      flex-wrap: wrap;
      gap: 10px;
    }
    .search-bar input[type="text"] {
      flex: 1 1 260px;
      padding: 11px 14px;
      font-size: 15px;
      border: 1px solid var(--border);
      border-radius: 8px;
      outline: none;
    }
    .search-bar input[type="text"]:focus {
      border-color: var(--primary);
    }
    .search-bar select {
      padding: 11px 12px;
      font-size: 14px;
      border: 1px solid var(--border);
      border-radius: 8px;
      background: #fff;
      color: var(--text);
    }
    .btn {
      padding: 10px 18px;
      font-size: 14px;
      font-weight: 600;
      border: none;
      border-radius: 8px;
      cursor: pointer;
      transition: background 0.15s, opacity 0.15s;
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 6px;
    }
    .btn:disabled { opacity: 0.55; cursor: not-allowed; }
    .btn-primary { background: var(--primary); color: #fff; }
    .btn-primary:hover:not(:disabled) { background: var(--primary-hover); }
    .btn-sm { padding: 6px 12px; font-size: 13px; border-radius: 6px; }
    .btn-outline {
      background: #fff;
      color: var(--text);
      border: 1px solid var(--border);
    }
    .btn-outline:hover:not(:disabled) { background: #f9fafb; }
    .btn-danger {
      background: #fff;
      color: var(--danger);
      border: 1px solid #fecaca;
    }
    .btn-danger:hover:not(:disabled) { background: #fef2f2; }
    .progress-box {
      margin-top: 14px;
      padding: 12px 14px;
      border-radius: 8px;
      background: #eef2ff;
      border: 1px solid #c7d2fe;
      display: none;
    }
    .progress-box.active { display: block; }
    .progress-text {
      display: flex;
      justify-content: space-between;
      font-size: 13px;
      color: #3730a3;
      margin-bottom: 6px;
      font-weight: 500;
    }
    .progress-track {
      width: 100%;
      height: 8px;
      background: #c7d2fe;
      border-radius: 999px;
      overflow: hidden;
    }
    .progress-fill {
      height: 100%;
      width: 0%;
      background: var(--primary);
      transition: width 0.2s ease;
    }
    .section-header {
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      margin-bottom: 12px;
    }
    .section-header h2 {
      margin: 0;
      font-size: 16px;
      font-weight: 600;
    }
    .filter-pills {
      display: flex;
      gap: 6px;
    }
    .pill {
      padding: 4px 10px;
      font-size: 12px;
      border-radius: 999px;
      border: 1px solid var(--border);
      background: #fff;
      color: var(--muted);
      cursor: pointer;
    }
    .pill.active {
      background: var(--primary);
      color: #fff;
      border-color: var(--primary);
    }
    .engine-tag {
      display: inline-block;
      padding: 2px 8px;
      font-size: 11px;
      font-weight: 600;
      border-radius: 999px;
      white-space: nowrap;
    }
    .engine-sonovel {
      background: #e0f2fe;
      color: #0369a1;
    }
    .engine-lncrawl {
      background: #f3e8ff;
      color: #6d28d9;
    }
    .table-wrap { overflow-x: auto; }
    table {
      width: 100%;
      border-collapse: collapse;
      font-size: 14px;
    }
    th, td {
      padding: 10px 10px;
      text-align: left;
      border-bottom: 1px solid var(--border);
      vertical-align: middle;
    }
    th {
      font-size: 12px;
      font-weight: 600;
      color: var(--muted);
      background: #f9fafb;
      white-space: nowrap;
    }
    tr:hover td { background: #fafafa; }
    .source-link {
      color: var(--primary);
      text-decoration: none;
    }
    .source-link:hover { text-decoration: underline; }
    .empty {
      padding: 26px 12px;
      text-align: center;
      color: var(--muted);
      font-size: 14px;
    }
    .warn-banner {
      margin-top: 10px;
      padding: 8px 12px;
      border-radius: 8px;
      font-size: 12px;
      background: #fffbeb;
      color: #92400e;
      border: 1px solid #fde68a;
      display: none;
    }
    .warn-banner.show { display: block; }
    .ready-banner {
      margin-top: 10px;
      padding: 10px 14px;
      border-radius: 8px;
      font-size: 13px;
      background: #ecfdf5;
      color: #065f46;
      border: 1px solid #a7f3d0;
      display: none;
      align-items: center;
      justify-content: space-between;
      gap: 10px;
      flex-wrap: wrap;
    }
    .ready-banner.show { display: flex; }
    .toast {
      position: fixed;
      right: 20px;
      bottom: 20px;
      background: #111827;
      color: #fff;
      padding: 10px 16px;
      border-radius: 8px;
      font-size: 13px;
      box-shadow: 0 8px 20px rgba(0, 0, 0, 0.18);
      opacity: 0;
      pointer-events: none;
      transform: translateY(10px);
      transition: opacity 0.2s, transform 0.2s;
      z-index: 999;
    }
    .toast.show {
      opacity: 1;
      transform: translateY(0);
    }
  </style>
</head>
<body>
  <div class="container">
    <header>
      <div class="title-group">
        <h1>聚合搜书下载</h1>
        <p id="versionText">正在检测 SoNovel 与 lncrawl 引擎状态...</p>
      </div>
      <div class="badges">
        <div id="sonovelBadge" class="status-badge offline">SoNovel 检测中</div>
        <div id="lncrawlBadge" class="status-badge offline">lncrawl 检测中</div>
      </div>
    </header>

    <section class="card">
      <form id="searchForm" class="search-bar">
        <input id="keywordInput" type="text" placeholder="输入书名或作者（中文网文 / 英文轻小说均可）" autocomplete="off" required>
        <select id="scopeSelect" title="搜索引擎范围">
          <option value="fast">全部：SoNovel + lncrawl(中文源)</option>
          <option value="all">全部：SoNovel + lncrawl(全量300+源)</option>
          <option value="sonovel">仅 SoNovel</option>
          <option value="lncrawl_zh">仅 lncrawl (中文源)</option>
          <option value="lncrawl_all">仅 lncrawl (全量300+源)</option>
        </select>
        <select id="formatSelect" title="导出格式">
          <option value="epub">格式：EPUB</option>
          <option value="txt">格式：TXT</option>
          <option value="pdf">格式：PDF (仅SoNovel)</option>
          <option value="html">格式：HTML (仅SoNovel)</option>
        </select>
        <button id="searchBtn" type="submit" class="btn btn-primary">搜书</button>
      </form>

      <div id="warnBanner" class="warn-banner"></div>
      <div id="readyBanner" class="ready-banner"></div>

      <div id="progressBox" class="progress-box">
        <div class="progress-text">
          <span id="progressLabel">正在准备...</span>
          <span id="progressCount"></span>
        </div>
        <div class="progress-track">
          <div id="progressFill" class="progress-fill"></div>
        </div>
      </div>
    </section>

    <section class="card">
      <div class="section-header">
        <h2>搜索结果 <span id="resultCount" style="color:var(--muted);font-weight:400;font-size:13px;"></span></h2>
        <div class="filter-pills">
          <input id="resultFilterInput" type="text" placeholder="按书名/作者筛选..." style="padding:4px 10px;font-size:12px;border:1px solid var(--border);border-radius:999px;outline:none;">
          <button type="button" class="pill active" data-filter="all">全部</button>
          <button type="button" class="pill" data-filter="sonovel">SoNovel</button>
          <button type="button" class="pill" data-filter="lncrawl">lncrawl</button>
        </div>
      </div>
      <div id="resultsWrap" class="table-wrap">
        <div class="empty">输入书名或作者点击“搜书”，将同时聚合 SoNovel 与 lncrawl 的结果展示在下方。</div>
      </div>
    </section>

    <section class="card">
      <div class="section-header">
        <h2>已下载书籍（统一保存在 SoNovel/downloads）</h2>
        <button id="refreshBooksBtn" type="button" class="btn btn-outline btn-sm">刷新列表</button>
      </div>
      <div id="localBooksWrap" class="table-wrap">
        <div class="empty">加载中...</div>
      </div>
    </section>
  </div>

  <div id="toast" class="toast"></div>

  <script>
    const state = {
      searching: false,
      downloading: false,
      books: [],
      filter: 'all',
      localBooks: []
    };

    const keywordInput = document.getElementById('keywordInput');
    const scopeSelect = document.getElementById('scopeSelect');
    const formatSelect = document.getElementById('formatSelect');
    const searchBtn = document.getElementById('searchBtn');
    const searchForm = document.getElementById('searchForm');
    const resultsWrap = document.getElementById('resultsWrap');
    const resultCount = document.getElementById('resultCount');
    const resultFilterInput = document.getElementById('resultFilterInput');
    const localBooksWrap = document.getElementById('localBooksWrap');
    const refreshBooksBtn = document.getElementById('refreshBooksBtn');
    const progressBox = document.getElementById('progressBox');
    const progressLabel = document.getElementById('progressLabel');
    const progressCount = document.getElementById('progressCount');
    const progressFill = document.getElementById('progressFill');
    const sonovelBadge = document.getElementById('sonovelBadge');
    const lncrawlBadge = document.getElementById('lncrawlBadge');
    const versionText = document.getElementById('versionText');
    const warnBanner = document.getElementById('warnBanner');
    const readyBanner = document.getElementById('readyBanner');
    const toastEl = document.getElementById('toast');

    function showToast(msg) {
      toastEl.textContent = msg;
      toastEl.classList.add('show');
      clearTimeout(showToast._timer);
      showToast._timer = setTimeout(() => toastEl.classList.remove('show'), 3200);
    }

    function escapeHtml(str) {
      return String(str ?? '')
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;');
    }

    function formatSize(bytes) {
      if (!bytes) return '0 B';
      const units = ['B', 'KB', 'MB', 'GB'];
      const i = Math.floor(Math.log(bytes) / Math.log(1024));
      return (bytes / Math.pow(1024, i)).toFixed(2) + ' ' + units[i];
    }

    function formatTime(ts) {
      if (!ts) return '';
      return new Date(ts).toLocaleString('zh-CN');
    }

    function setProgress(active, label = '', current = 0, total = 0) {
      if (!active) {
        progressBox.classList.remove('active');
        progressFill.style.width = '0%';
        progressCount.textContent = '';
        return;
      }
      progressBox.classList.add('active');
      progressLabel.textContent = label;
      if (total > 0) {
        const pct = Math.min(100, Math.round((current / total) * 100));
        progressCount.textContent = `${current} / ${total} (${pct}%)`;
        progressFill.style.width = pct + '%';
      } else {
        progressCount.textContent = '';
        progressFill.style.width = '18%';
      }
    }

    async function loadStatus() {
      try {
        const res = await fetch('/api/status');
        const info = await res.json();
        if (info.sonovel?.ok) {
          sonovelBadge.textContent = `SoNovel v${info.sonovel.version || ''}`;
          sonovelBadge.classList.remove('offline');
        } else if (info.sonovel?.enabled === false) {
          sonovelBadge.textContent = '仅 lncrawl 模式';
          sonovelBadge.classList.remove('offline');
        } else {
          sonovelBadge.textContent = 'SoNovel 未连接';
          sonovelBadge.classList.add('offline');
        }
        if (info.lncrawl?.ready) {
          lncrawlBadge.textContent = `lncrawl 就绪 (${info.lncrawl.totalSources}源)`;
          lncrawlBadge.classList.remove('offline');
        } else if (info.lncrawl?.available) {
          lncrawlBadge.textContent = 'lncrawl 初始化中';
          lncrawlBadge.classList.remove('offline');
        } else {
          lncrawlBadge.textContent = 'lncrawl 未启用';
          lncrawlBadge.classList.add('offline');
        }
        versionText.textContent = '双引擎聚合搜书 · 结果合并展示 · 统一导出到本地 downloads 目录';
      } catch (e) {
        versionText.textContent = '无法连接本地 UI 服务';
      }
    }

    document.querySelectorAll('.pill').forEach(btn => {
      btn.addEventListener('click', () => {
        document.querySelectorAll('.pill').forEach(b => b.classList.remove('active'));
        btn.classList.add('active');
        state.filter = btn.dataset.filter;
        renderResults();
      });
    });

    resultFilterInput.addEventListener('input', renderResults);

    function renderResults() {
      const filterText = (resultFilterInput.value || '').trim().toLowerCase();
      const filterTokens = filterText ? filterText.split(/\\s+/).filter(Boolean) : [];
      const visible = state.books
        .map((item, idx) => ({ item, idx }))
        .filter(({ item }) => {
          if (state.filter !== 'all' && item.engine !== state.filter) return false;
          if (!filterTokens.length) return true;
          const combined = `${item.bookName || ''} ${item.author || ''}`.toLowerCase();
          return filterTokens.every(t => combined.includes(t));
        });

      const snCount = state.books.filter(b => b.engine === 'sonovel').length;
      const lnCount = state.books.filter(b => b.engine === 'lncrawl').length;
      resultCount.textContent = state.books.length
        ? `(共 ${state.books.length} 条 · SoNovel ${snCount} / lncrawl ${lnCount})`
        : '';

      if (!visible.length) {
        resultsWrap.innerHTML = '<div class="empty">当前筛选条件下暂无结果。</div>';
        return;
      }

      const rows = visible.map(({ item, idx }, i) => {
        const engineClass = item.engine === 'lncrawl' ? 'engine-lncrawl' : 'engine-sonovel';
        const engineName = item.engine === 'lncrawl' ? 'lncrawl' : 'SoNovel';
        return `
          <tr>
            <td>${i + 1}</td>
            <td><span class="engine-tag ${engineClass}">${engineName}</span></td>
            <td style="font-weight:600;">${escapeHtml(item.bookName)}</td>
            <td>${escapeHtml(item.author || '-')}</td>
            <td>${escapeHtml(item.latestChapter || '-')}</td>
            <td style="color:var(--muted);font-size:12px;">${escapeHtml(item.lastUpdateTime || '-')}</td>
            <td><a class="source-link" href="${escapeHtml(item.url)}" target="_blank" rel="noreferrer">${escapeHtml(item.sourceName || '源站')}</a></td>
            <td style="white-space:nowrap;">
              <button class="btn btn-primary btn-sm" onclick="downloadBook(${idx})" ${state.downloading ? 'disabled' : ''}>下载</button>
            </td>
          </tr>
        `;
      }).join('');

      resultsWrap.innerHTML = `
        <table>
          <thead>
            <tr>
              <th>#</th>
              <th>引擎</th>
              <th>书名</th>
              <th>作者</th>
              <th>最新章节 / 简介</th>
              <th>最后更新</th>
              <th>书源</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>${rows}</tbody>
        </table>
      `;
    }

    function renderLocalBooks() {
      if (!state.localBooks.length) {
        localBooksWrap.innerHTML = '<div class="empty">暂无已下载书籍。</div>';
        return;
      }
      const rows = state.localBooks.map(book => `
        <tr>
          <td style="font-weight:500;">${escapeHtml(book.name)}</td>
          <td style="white-space:nowrap;">${formatSize(book.size)}</td>
          <td style="color:var(--muted);font-size:12px;white-space:nowrap;">${formatTime(book.timestamp)}</td>
          <td style="white-space:nowrap;display:flex;gap:8px;">
            <a class="btn btn-outline btn-sm" style="text-decoration:none;" href="/api/book-download?filename=${encodeURIComponent(book.name)}" download="${escapeHtml(book.name)}">保存到本地</a>
            <button class="btn btn-danger btn-sm" onclick="deleteBook('${escapeHtml(book.name).replace(/'/g, "\\'")}')">删除</button>
          </td>
        </tr>
      `).join('');
      localBooksWrap.innerHTML = `
        <table>
          <thead>
            <tr>
              <th>文件名</th>
              <th>大小</th>
              <th>时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>${rows}</tbody>
        </table>
      `;
    }

    async function fetchLocalBooks() {
      try {
        const res = await fetch('/api/local-books');
        const json = await res.json();
        const list = Array.isArray(json?.data) ? json.data : [];
        list.sort((a, b) => (b.timestamp || 0) - (a.timestamp || 0));
        state.localBooks = list;
        renderLocalBooks();
        return list;
      } catch (e) {
        localBooksWrap.innerHTML = `<div class="empty">获取本地书籍列表失败：${escapeHtml(e.message)}</div>`;
        return [];
      }
    }

    searchForm.addEventListener('submit', async (e) => {
      e.preventDefault();
      const kw = keywordInput.value.trim();
      if (!kw || state.searching) return;

      const scope = scopeSelect.value;
      state.searching = true;
      searchBtn.disabled = true;
      searchBtn.textContent = '搜索中...';
      warnBanner.classList.remove('show');
      setProgress(true, `正在搜索「${kw}」...`);

      try {
        const res = await fetch(`/api/search/unified?kw=${encodeURIComponent(kw)}&scope=${encodeURIComponent(scope)}`);
        const json = await res.json();
        state.books = Array.isArray(json?.data?.items) ? json.data.items : [];
        const errors = Array.isArray(json?.data?.errors) ? json.data.errors : [];
        if (errors.length) {
          warnBanner.textContent = '部分引擎提示：' + errors.join('；');
          warnBanner.classList.add('show');
        }
        renderResults();
        showToast(`搜索完成，共找到 ${state.books.length} 条结果`);
      } catch (err) {
        showToast('搜索失败：' + err.message);
      } finally {
        state.searching = false;
        searchBtn.disabled = false;
        searchBtn.textContent = '搜书';
        if (!state.downloading) setProgress(false);
      }
    });

    function showReadyBanner(filename) {
      if (!filename) return;
      const url = `/api/book-download?filename=${encodeURIComponent(filename)}`;
      readyBanner.innerHTML = `
        <span>下载完成：<strong>${escapeHtml(filename)}</strong>（已存至电脑 <code>SoNovel/downloads</code>）</span>
        <a class="btn btn-primary btn-sm" style="text-decoration:none;" href="${url}" download="${escapeHtml(filename)}">保存到浏览器下载目录</a>
      `;
      readyBanner.classList.add('show');
    }

    function triggerBrowserDownload(filename) {
      if (!filename) return;
      showReadyBanner(filename);
      const a = document.createElement('a');
      a.href = `/api/book-download?filename=${encodeURIComponent(filename)}`;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
    }

    async function downloadViaSonovel(item, fmt) {
      setProgress(true, `[SoNovel] 正在下载《${item.bookName}》(${fmt.toUpperCase()})...`);
      const params = new URLSearchParams();
      for (const [k, v] of Object.entries(item.raw || {})) {
        if (v !== null && v !== undefined) params.set(k, String(v));
      }
      params.set('format', fmt);

      const resp = await fetch(`/api/book-fetch?${params.toString()}`);
      if (!resp.ok) {
        let errMsg = `HTTP ${resp.status}`;
        try {
          const errJson = await resp.json();
          if (errJson?.message) errMsg = errJson.message;
        } catch (_) {}
        throw new Error(errMsg);
      }
      const latestList = await fetchLocalBooks();
      showToast(`《${item.bookName}》下载完成！`);
      if (latestList.length > 0) {
        triggerBrowserDownload(latestList[0].name);
      }
    }

    async function downloadViaLncrawl(item, fmt) {
      let actualFmt = fmt;
      if (fmt === 'pdf' || fmt === 'html') {
        actualFmt = 'epub';
        showToast('lncrawl 当前支持 EPUB / TXT，已自动切换为 EPUB');
      }
      setProgress(true, `[lncrawl] 正在提交下载《${item.bookName}》...`);
      const startRes = await fetch('/api/lncrawl/download', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          url: item.url,
          format: actualFmt,
          bookName: item.bookName
        })
      });
      const startJson = await startRes.json();
      if (!startRes.ok || !startJson?.jobId) {
        throw new Error(startJson?.message || '启动 lncrawl 下载失败');
      }

      const jobId = startJson.jobId;
      while (true) {
        await new Promise(r => setTimeout(r, 600));
        const stRes = await fetch(`/api/lncrawl/job?jobId=${encodeURIComponent(jobId)}`);
        const job = await stRes.json();
        setProgress(true, `[lncrawl] ${job.message || '下载中...'}`, job.current || 0, job.total || 0);
        if (job.status === 'done') {
          await fetchLocalBooks();
          showToast(`《${item.bookName}》下载完成！`);
          triggerBrowserDownload(job.filename);
          return;
        }
        if (job.status === 'error') {
          throw new Error(job.error || job.message || 'lncrawl 下载失败');
        }
      }
    }

    window.downloadBook = async (idx) => {
      const item = state.books[idx];
      if (!item || state.downloading) return;

      state.downloading = true;
      renderResults();
      const fmt = formatSelect.value || 'epub';
      try {
        if (item.engine === 'lncrawl') {
          await downloadViaLncrawl(item, fmt);
        } else {
          await downloadViaSonovel(item, fmt);
        }
      } catch (err) {
        showToast('下载失败：' + err.message);
      } finally {
        state.downloading = false;
        setProgress(false);
        renderResults();
      }
    };

    window.deleteBook = async (filename) => {
      if (!confirm(`确定删除《${filename}》吗？`)) return;
      try {
        const res = await fetch(`/api/book-delete?filename=${encodeURIComponent(filename)}`);
        const json = await res.json();
        if (json?.code === 200) {
          showToast('已删除');
          await fetchLocalBooks();
        } else {
          showToast('删除失败：' + (json?.message || '未知错误'));
        }
      } catch (err) {
        showToast('删除失败：' + err.message);
      }
    };

    refreshBooksBtn.addEventListener('click', fetchLocalBooks);

    function initSSE() {
      const es = new EventSource('/api/download-progress');
      es.onmessage = (e) => {
        if (!state.downloading) return;
        try {
          const data = JSON.parse(e.data);
          if (data?.type === 'download-progress') {
            setProgress(true, '[SoNovel] 正在下载章节并合并导出...', data.index || 0, data.total || 0);
          }
        } catch (_) {}
      };
    }

    loadStatus();
    fetchLocalBooks();
    initSSE();
  </script>
</body>
</html>
"""


def read_web_port(config_path: Path) -> int:
    """Return configured SoNovel web port, defaulting to 7765."""
    if not config_path.exists():
        return 7765
    content = config_path.read_text(encoding="utf-8")
    match = re.search(r"(?ms)^\[web\].*?^port\s*=\s*(\d+)", content)
    return int(match.group(1)) if match else 7765


def ensure_web_enabled(config_path: Path) -> None:
    """Enable [web] server in SoNovel config.ini while preserving comments."""
    if not config_path.exists():
        raise FileNotFoundError(f"未找到配置文件: {config_path}")

    lines = config_path.read_text(encoding="utf-8").splitlines(keepends=True)
    in_web_section = False
    updated = False
    out_lines: list[str] = []

    for line in lines:
        stripped = line.strip()
        if stripped.startswith("[") and stripped.endswith("]"):
            in_web_section = stripped.lower() == "[web]"
        elif in_web_section and re.match(r"^enabled\s*=\s*0\b", stripped):
            line = re.sub(r"^(enabled\s*=\s*)0\b", r"\g<1>1", line)
            updated = True
        out_lines.append(line)

    if updated:
        config_path.write_text("".join(out_lines), encoding="utf-8")


def is_port_open(host: str, port: int) -> bool:
    """Check whether TCP port is accepting connections."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.settimeout(0.6)
        return sock.connect_ex((host, port)) == 0


def is_sonovel_available(port: int) -> bool:
    """Return True if SoNovel is already running or can be launched locally."""
    if is_port_open("127.0.0.1", port):
        return True
    if sys.platform == "win32" and EXE_PATH.exists() and CONFIG_PATH.exists():
        return True
    return False


def ensure_backend_running(port: int) -> subprocess.Popen | None:
    """Start sonovel.exe if backend web port is not already listening."""
    if is_port_open("127.0.0.1", port):
        print(f"[INFO] SoNovel 后端已在 127.0.0.1:{port} 运行。")
        return None

    if not EXE_PATH.exists():
        raise FileNotFoundError(f"未找到可执行文件: {EXE_PATH}")

    log_file = LOG_PATH.open("ab")
    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    proc = subprocess.Popen(
        [str(EXE_PATH)],
        cwd=str(SONOVEL_DIR),
        stdin=subprocess.DEVNULL,
        stdout=log_file,
        stderr=subprocess.STDOUT,
        creationflags=creation_flags,
    )

    deadline = time.monotonic() + 25.0
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"sonovel.exe 启动失败（退出码 {proc.returncode}），请查看 {LOG_PATH}")
        if is_port_open("127.0.0.1", port):
            print(f"[INFO] SoNovel 后端已启动 (127.0.0.1:{port})。")
            return proc
        time.sleep(0.4)

    proc.terminate()
    raise TimeoutError(f"等待 SoNovel 后端端口 {port} 就绪超时，请查看 {LOG_PATH}")


def search_sonovel(backend_port: int, keyword: str) -> list[dict]:
    """Query SoNovel aggregated search endpoint and normalize results."""
    url = f"http://127.0.0.1:{backend_port}/search/aggregated?kw={urllib.parse.quote(keyword)}"
    req = urllib.request.Request(url, method="GET")
    with urllib.request.urlopen(req, timeout=60) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    raw_items = payload.get("data") or []
    items: list[dict] = []
    for entry in raw_items:
        items.append(
            {
                "engine": "sonovel",
                "bookName": entry.get("bookName", ""),
                "author": entry.get("author", "-") or "-",
                "latestChapter": entry.get("latestChapter", "-") or "-",
                "lastUpdateTime": entry.get("lastUpdateTime", "-") or "-",
                "sourceName": entry.get("sourceName", "-") or "-",
                "url": entry.get("url", ""),
                "raw": entry,
            }
        )
    return items


def run_unified_search(
    backend_port: int,
    keyword: str,
    scope: str,
    sonovel_enabled: bool = True,
) -> dict:
    """Run SoNovel and lncrawl searches concurrently according to selected scope."""
    want_sonovel = scope in ("fast", "all", "sonovel")
    use_sonovel = want_sonovel and sonovel_enabled
    use_lncrawl = scope in ("fast", "all", "lncrawl_zh", "lncrawl_all")
    lncrawl_mode = "all" if scope in ("all", "lncrawl_all") else "zh"

    items: list[dict] = []
    errors: list[str] = []

    if scope == "sonovel" and not sonovel_enabled:
        errors.append("当前为 lncrawl 轻量模式（如 Termux 手机端），未启用 SoNovel 后端")

    with ThreadPoolExecutor(max_workers=2) as pool:
        f_sn = pool.submit(search_sonovel, backend_port, keyword) if use_sonovel else None
        f_ln = pool.submit(LNCRAWL.search, keyword, lncrawl_mode) if use_lncrawl else None

        if f_sn is not None:
            try:
                items.extend(f_sn.result())
            except Exception as exc:  # noqa: BLE001
                errors.append(f"SoNovel: {exc}")

        if f_ln is not None:
            try:
                items.extend(f_ln.result())
            except Exception as exc:  # noqa: BLE001
                errors.append(f"lncrawl: {exc}")

    kw_lower = keyword.strip().lower()

    def sort_key(item: dict) -> tuple[int, float, int]:
        title = str(item.get("bookName") or "").strip().lower()
        author = str(item.get("author") or "").strip().lower()
        in_title_or_author = 0 if (kw_lower in title or kw_lower in author) else 1
        ratio = max(
            SequenceMatcher(None, kw_lower, title).ratio(),
            SequenceMatcher(None, kw_lower, author).ratio(),
        )
        engine_order = 0 if item.get("engine") == "sonovel" else 1
        return (in_title_or_author, -ratio, engine_order)

    items.sort(key=sort_key)
    return {"items": items, "errors": errors}


def make_handler(backend_port: int, sonovel_enabled: bool = True) -> type[BaseHTTPRequestHandler]:
    """Create HTTP handler class bound to the backend SoNovel port."""

    class UnifiedUIHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: object) -> None:
            return

        def _send_json(self, status: int, payload: object) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(body)

        def do_OPTIONS(self) -> None:
            self.send_response(204)
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type")
            self.end_headers()

        @staticmethod
        def _resolve_download_file(filename: str) -> Path | None:
            if not filename:
                return None
            base = DOWNLOADS_DIR.resolve()
            candidate = (base / Path(filename).name).resolve()
            if candidate.parent != base:
                return None
            return candidate

        def _handle_local_books(self) -> None:
            DOWNLOADS_DIR.mkdir(parents=True, exist_ok=True)
            items = []
            for entry in DOWNLOADS_DIR.iterdir():
                if entry.is_file():
                    stat = entry.stat()
                    items.append(
                        {
                            "name": entry.name,
                            "size": stat.st_size,
                            "timestamp": int(stat.st_mtime * 1000),
                        }
                    )
            items.sort(key=lambda x: x["timestamp"], reverse=True)
            self._send_json(200, {"code": 200, "message": "OK", "data": items})

        def _handle_book_download(self, filename: str) -> None:
            target = self._resolve_download_file(filename)
            if target is None or not target.is_file():
                self._send_json(404, {"code": 404, "message": f"未找到文件: {filename}"})
                return

            ext = target.suffix.lower()
            mime_map = {
                ".epub": "application/epub+zip",
                ".txt": "text/plain; charset=utf-8",
                ".pdf": "application/pdf",
                ".html": "text/html; charset=utf-8",
            }
            content_type = mime_map.get(ext) or mimetypes.guess_type(target.name)[0] or "application/octet-stream"
            ascii_fallback = re.sub(r"[^A-Za-z0-9._-]", "_", target.name) or f"book{ext}"
            utf8_encoded = urllib.parse.quote(target.name, safe="")
            disposition = f'attachment; filename="{ascii_fallback}"; filename*=UTF-8\'\'{utf8_encoded}'

            size = target.stat().st_size
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Disposition", disposition)
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()

            with target.open("rb") as fh:
                while True:
                    chunk = fh.read(64 * 1024)
                    if not chunk:
                        break
                    self.wfile.write(chunk)

        def _handle_book_delete(self, filename: str) -> None:
            target = self._resolve_download_file(filename)
            if target is None or not target.is_file():
                self._send_json(404, {"code": 404, "message": f"未找到文件: {filename}"})
                return
            target.unlink()
            self._send_json(200, {"code": 200, "message": "已删除"})

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            query = urllib.parse.parse_qs(parsed.query)

            if path in ("/", "/index.html"):
                body = HTML_PAGE.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(body)
                return

            if path == "/favicon.ico":
                self.send_response(204)
                self.end_headers()
                return

            if path == "/api/status":
                self._handle_status()
                return

            if path == "/api/local-books":
                self._handle_local_books()
                return

            if path == "/api/book-download":
                filename = (query.get("filename") or [""])[0]
                self._handle_book_download(filename)
                return

            if path == "/api/book-delete":
                filename = (query.get("filename") or [""])[0]
                self._handle_book_delete(filename)
                return

            if path == "/api/search/unified":
                kw = (query.get("kw") or [""])[0].strip()
                scope = (query.get("scope") or ["fast"])[0].strip()
                if not kw:
                    self._send_json(400, {"code": 400, "message": "缺少搜索关键词"})
                    return
                result = run_unified_search(backend_port, kw, scope, sonovel_enabled=sonovel_enabled)
                self._send_json(200, {"code": 200, "data": result})
                return

            if path == "/api/lncrawl/job":
                job_id = (query.get("jobId") or [""])[0].strip()
                job = LNCRAWL.get_job(job_id)
                if not job:
                    self._send_json(404, {"code": 404, "message": "任务不存在"})
                else:
                    self._send_json(200, job)
                return

            if path == "/api/download-progress":
                self._proxy_sse()
                return

            if path.startswith("/api/"):
                self._proxy_http(self.path[4:])
                return

            self.send_error(404, "Not Found")

        def do_POST(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path != "/api/lncrawl/download":
                self.send_error(404, "Not Found")
                return

            length = int(self.headers.get("Content-Length") or "0")
            raw_body = self.rfile.read(length) if length > 0 else b"{}"
            try:
                body = json.loads(raw_body.decode("utf-8"))
                url = str(body.get("url") or "").strip()
                fmt = str(body.get("format") or "epub").strip()
                book_name = str(body.get("bookName") or "").strip()
                if not url:
                    self._send_json(400, {"code": 400, "message": "缺少书籍 URL"})
                    return
                job_id = LNCRAWL.start_download(url, fmt, book_name)
                self._send_json(200, {"code": 200, "jobId": job_id})
            except Exception as exc:  # noqa: BLE001
                self._send_json(500, {"code": 500, "message": str(exc)})

        def _handle_status(self) -> None:
            sn_ok = False
            sn_version = ""
            if sonovel_enabled:
                try:
                    req = urllib.request.Request(f"http://127.0.0.1:{backend_port}/config", method="GET")
                    with urllib.request.urlopen(req, timeout=2) as resp:
                        cfg = json.loads(resp.read().decode("utf-8"))
                        sn_ok = True
                        sn_version = str((cfg.get("data") or {}).get("version") or "")
                except Exception:  # noqa: BLE001
                    pass

            self._send_json(
                200,
                {
                    "sonovel": {"ok": sn_ok, "enabled": sonovel_enabled, "version": sn_version},
                    "lncrawl": LNCRAWL.status(),
                },
            )

        def _proxy_http(self, target_path: str) -> None:
            url = f"http://127.0.0.1:{backend_port}{target_path}"
            req = urllib.request.Request(url, method="GET")
            try:
                with urllib.request.urlopen(req, timeout=300) as resp:
                    status = resp.status
                    headers = resp.headers
                    data = resp.read()
            except urllib.error.HTTPError as err:
                status = err.code
                headers = err.headers
                data = err.read()
            except Exception as exc:  # noqa: BLE001
                self._send_json(502, {"code": 502, "message": f"后端请求失败: {exc}"})
                return

            self.send_response(status)
            for h in ("Content-Type", "Content-Disposition", "Cache-Control"):
                val = headers.get(h)
                if val:
                    self.send_header(h, val)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def _proxy_sse(self) -> None:
            if not sonovel_enabled:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                try:
                    self.wfile.write(b": lncrawl-only mode\n\n")
                    self.wfile.flush()
                except OSError:
                    pass
                return

            conn = http.client.HTTPConnection("127.0.0.1", backend_port, timeout=300)
            try:
                conn.request("GET", "/download-progress", headers={"Accept": "text/event-stream"})
                resp = conn.getresponse()
                self.send_response(resp.status)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "keep-alive")
                self.end_headers()

                while True:
                    chunk = resp.readline()
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass
            finally:
                conn.close()

    return UnifiedUIHandler


class ExclusiveThreadingHTTPServer(ThreadingHTTPServer):
    # On Windows, SO_REUSEADDR allows multiple processes to bind the same port;
    # on POSIX/Termux, allow reuse so quick widget restarts don't hit TIME_WAIT.
    allow_reuse_address = os.name != "nt"


def get_lan_ip() -> str | None:
    """Best-effort LAN IP detection for connecting from mobile devices on the same Wi-Fi."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:  # noqa: BLE001
        return None


def main() -> int:
    explicit_port: int | None = None
    ui_host = UI_HOST
    force_lncrawl_only = "--lncrawl-only" in sys.argv
    for i, arg in enumerate(sys.argv[1:], start=1):
        if arg.startswith("--port="):
            explicit_port = int(arg.split("=", 1)[1])
        elif arg == "--port" and i + 1 < len(sys.argv):
            explicit_port = int(sys.argv[i + 1])
        elif arg.startswith("--host="):
            ui_host = arg.split("=", 1)[1]
        elif arg == "--host" and i + 1 < len(sys.argv):
            ui_host = sys.argv[i + 1]

    backend_port = read_web_port(CONFIG_PATH)
    sonovel_enabled = (not force_lncrawl_only) and is_sonovel_available(backend_port)
    backend_proc: subprocess.Popen | None = None
    if sonovel_enabled:
        ensure_web_enabled(CONFIG_PATH)
        backend_proc = ensure_backend_running(backend_port)
    else:
        print("[INFO] 未检测到本地 SoNovel 运行环境，已自动以 lncrawl 轻量模式启动（适用于 Termux/纯 Python 环境）。")

    # Warm up lncrawl source index in background so UI starts immediately.
    threading.Thread(target=LNCRAWL.initialize, daemon=True).start()

    handler_cls = make_handler(backend_port, sonovel_enabled=sonovel_enabled)
    if explicit_port is not None:
        ui_port = explicit_port
        server = ExclusiveThreadingHTTPServer((ui_host, ui_port), handler_cls)
    else:
        server = None
        ui_port = UI_PORT
        for candidate in range(UI_PORT, UI_PORT + 20):
            try:
                server = ExclusiveThreadingHTTPServer((ui_host, candidate), handler_cls)
                ui_port = candidate
                break
            except OSError:
                continue
        if server is None:
            raise RuntimeError(f"端口 {UI_PORT}-{UI_PORT + 19} 均已被占用，无法启动 UI 服务。")

    local_url = f"http://127.0.0.1:{ui_port}"
    print(f"[READY] 聚合搜书 UI 已启动: {local_url}")
    lan_ip = get_lan_ip()
    if lan_ip and ui_host == "0.0.0.0":
        print(f"[INFO] 局域网 / 安卓端可访问地址: http://{lan_ip}:{ui_port}")
    print("[INFO] 按 Ctrl+C 退出服务。")

    if "--no-browser" not in sys.argv:
        webbrowser.open(local_url)

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[INFO] 正在关闭服务...")
    finally:
        server.server_close()
        if backend_proc is not None and backend_proc.poll() is None:
            if os.name == "nt":
                subprocess.run(
                    ["taskkill", "/F", "/T", "/PID", str(backend_proc.pid)],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    check=False,
                )
            else:
                backend_proc.terminate()
                try:
                    backend_proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    backend_proc.kill()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
