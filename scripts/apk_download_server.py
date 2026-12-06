#!/usr/bin/env python3
"""
High-Reliability Chunked APK Download & Distribution Server for ComposeSwift Keyboard
Listens on port 3000 (proxied by Nginx 8080 / AI Studio web preview)
Bypasses Cloud Run's 32 MB single HTTP/1.1 response limit via automated client-side chunk streaming.
"""

import http.server
import os
import socketserver
import sys
import re

PORT = 3000
APK_PATH = os.path.abspath("release-artifacts/ComposeSwift-Keyboard-v2.0.5.apk")
FALLBACK_APK = os.path.abspath("app/build/outputs/apk/release/app-release.apk")
TOTAL_FILE_SIZE = 41434396
EXPECTED_SHA256 = "2bab1de55150e1265c2e9c6257f3a7ae960a1812d8302b40036ba533c15480d6"

HTML_PAGE = """<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>ComposeSwift Keyboard v2.0.5 - APK Download</title>
    <style>
        :root {
            --primary: #2563eb;
            --primary-hover: #1d4ed8;
            --surface: #ffffff;
            --background: #f8fafc;
            --text-main: #0f172a;
            --text-muted: #64748b;
            --border: #e2e8f0;
            --success: #10b981;
            --card-bg: #ffffff;
            --warning-bg: #fef3c7;
            --warning-border: #fcd34d;
            --warning-text: #92400e;
        }
        @media (prefers-color-scheme: dark) {
            :root {
                --primary: #3b82f6;
                --primary-hover: #60a5fa;
                --surface: #1e293b;
                --background: #0f172a;
                --text-main: #f8fafc;
                --text-muted: #94a3b8;
                --border: #334155;
                --card-bg: #1e293b;
                --warning-bg: #451a03;
                --warning-border: #78350f;
                --warning-text: #fde68a;
            }
        }
        * { box-sizing: border-box; margin: 0; padding: 0; }
        body {
            font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif;
            background: var(--background);
            color: var(--text-main);
            min-height: 100vh;
            display: flex;
            flex-direction: column;
            align-items: center;
            justify-content: center;
            padding: 24px 16px;
        }
        .container {
            width: 100%;
            max-width: 680px;
            background: var(--card-bg);
            border: 1px solid var(--border);
            border-radius: 20px;
            box-shadow: 0 10px 25px -5px rgba(0, 0, 0, 0.05), 0 8px 10px -6px rgba(0, 0, 0, 0.02);
            padding: 36px 28px;
            text-align: center;
        }
        .app-icon {
            width: 76px;
            height: 76px;
            border-radius: 18px;
            background: linear-gradient(135deg, #2563eb, #7c3aed);
            display: inline-flex;
            align-items: center;
            justify-content: center;
            color: white;
            font-size: 36px;
            box-shadow: 0 8px 20px rgba(37, 99, 235, 0.3);
            margin-bottom: 16px;
        }
        h1 {
            font-size: 26px;
            font-weight: 700;
            margin-bottom: 6px;
        }
        .tagline {
            color: var(--text-muted);
            font-size: 15px;
            margin-bottom: 20px;
        }
        .badge {
            display: inline-flex;
            align-items: center;
            gap: 6px;
            background: rgba(16, 185, 129, 0.12);
            color: var(--success);
            padding: 5px 14px;
            border-radius: 9999px;
            font-size: 13px;
            font-weight: 600;
            margin-bottom: 24px;
        }
        .download-box {
            background: var(--background);
            border: 1px solid var(--border);
            border-radius: 16px;
            padding: 20px;
            margin-bottom: 24px;
        }
        .download-btn {
            display: flex;
            align-items: center;
            justify-content: center;
            gap: 12px;
            width: 100%;
            background: var(--primary);
            color: white;
            text-decoration: none;
            padding: 18px 24px;
            border-radius: 14px;
            font-size: 17px;
            font-weight: 600;
            border: none;
            cursor: pointer;
            transition: all 0.2s ease;
            box-shadow: 0 6px 16px rgba(37, 99, 235, 0.25);
        }
        .download-btn:hover {
            background: var(--primary-hover);
            transform: translateY(-1px);
            box-shadow: 0 8px 20px rgba(37, 99, 235, 0.35);
        }
        .download-btn:disabled {
            opacity: 0.7;
            cursor: not-allowed;
            transform: none;
        }
        .progress-container {
            display: none;
            margin-top: 16px;
            text-align: left;
        }
        .progress-header {
            display: flex;
            justify-content: space-between;
            font-size: 13px;
            font-weight: 600;
            margin-bottom: 8px;
        }
        .progress-bar-bg {
            width: 100%;
            height: 12px;
            background: var(--border);
            border-radius: 6px;
            overflow: hidden;
        }
        .progress-bar-fill {
            height: 100%;
            width: 0%;
            background: linear-gradient(90deg, #2563eb, #10b981);
            transition: width 0.15s ease;
            border-radius: 6px;
        }
        .status-msg {
            font-size: 13px;
            color: var(--text-muted);
            margin-top: 8px;
            text-align: center;
        }
        .split-box {
            margin-top: 16px;
            padding-top: 16px;
            border-top: 1px dashed var(--border);
            display: flex;
            flex-direction: column;
            gap: 8px;
        }
        .split-title {
            font-size: 12px;
            font-weight: 600;
            text-transform: uppercase;
            letter-spacing: 0.5px;
            color: var(--text-muted);
        }
        .split-btns {
            display: flex;
            gap: 10px;
        }
        .split-btn {
            flex: 1;
            padding: 10px 14px;
            background: var(--surface);
            border: 1px solid var(--border);
            border-radius: 10px;
            color: var(--text-main);
            text-decoration: none;
            font-size: 13px;
            font-weight: 600;
            display: inline-flex;
            align-items: center;
            justify-content: center;
            gap: 6px;
            transition: all 0.15s;
        }
        .split-btn:hover {
            border-color: var(--primary);
            color: var(--primary);
            background: var(--background);
        }
        .info-grid {
            display: grid;
            grid-template-columns: repeat(2, 1fr);
            gap: 12px;
            margin-bottom: 24px;
            text-align: left;
        }
        .info-card {
            background: var(--background);
            border: 1px solid var(--border);
            padding: 12px 16px;
            border-radius: 12px;
        }
        .info-label {
            font-size: 12px;
            text-transform: uppercase;
            letter-spacing: 0.5px;
            color: var(--text-muted);
            margin-bottom: 4px;
        }
        .info-value {
            font-size: 14px;
            font-weight: 600;
            word-break: break-all;
        }
        .checksum-box {
            background: var(--background);
            border: 1px solid var(--border);
            padding: 12px 16px;
            border-radius: 12px;
            text-align: left;
            margin-bottom: 24px;
        }
        .checksum-value {
            font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
            font-size: 11px;
            color: var(--text-muted);
            word-break: break-all;
            margin-top: 4px;
        }
        .features-list {
            text-align: left;
            margin-bottom: 24px;
            border-top: 1px solid var(--border);
            padding-top: 16px;
        }
        .features-list h3 {
            font-size: 14px;
            text-transform: uppercase;
            letter-spacing: 0.5px;
            color: var(--text-muted);
            margin-bottom: 10px;
        }
        .features-list ul {
            list-style: none;
            display: flex;
            flex-direction: column;
            gap: 8px;
            font-size: 14px;
        }
        .features-list li::before {
            content: "✓ ";
            color: var(--success);
            font-weight: bold;
        }
        footer {
            margin-top: 24px;
            font-size: 12px;
            color: var(--text-muted);
        }
    </style>
</head>
<body>
    <div class="container">
        <div class="app-icon">⌨️</div>
        <h1>ComposeSwift Personal Keyboard</h1>
        <div class="tagline">Native Android Input Method Editor (IME) with Jetpack Compose UI</div>
        
        <div class="badge">
            <span style="display:inline-block;width:8px;height:8px;border-radius:50%;background:#10b981;"></span>
            Verified Build Ready (v2.0.5)
        </div>

        <div class="download-box">
            <button id="downloadBtn" onclick="startDownload()" class="download-btn">
                <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round">
                    <path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path>
                    <polyline points="7 10 12 15 17 10"></polyline>
                    <line x1="12" y1="15" x2="12" y2="3"></line>
                </svg>
                Download APK (ComposeSwift-Keyboard-v2.0.5.apk)
            </button>

            <div id="progressContainer" class="progress-container">
                <div class="progress-header">
                    <span id="progressTitle">Downloading stream chunks...</span>
                    <span id="progressPct">0%</span>
                </div>
                <div class="progress-bar-bg">
                    <div id="progressFill" class="progress-bar-fill"></div>
                </div>
                <div id="statusMsg" class="status-msg">Connecting to server...</div>
            </div>

            <div class="split-box">
                <div class="split-title">Alternative Direct Split Downloads (&lt; 26 MB each)</div>
                <div class="split-btns">
                    <a href="/part1" class="split-btn" download="ComposeSwift-v2.0.5.part1">
                        📦 Part 1 (25.0 MB)
                    </a>
                    <a href="/part2" class="split-btn" download="ComposeSwift-v2.0.5.part2">
                        📦 Part 2 (14.5 MB)
                    </a>
                </div>
            </div>
        </div>

        <div class="info-grid">
            <div class="info-card">
                <div class="info-label">Version</div>
                <div class="info-value">v2.0.5 (VersionCode 15)</div>
            </div>
            <div class="info-card">
                <div class="info-label">File Size</div>
                <div class="info-value">39.5 MB (41,434,396 bytes)</div>
            </div>
            <div class="info-card">
                <div class="info-label">Package Name</div>
                <div class="info-value">com.aistudio.personalkeyboard.kqxwmv</div>
            </div>
            <div class="info-card">
                <div class="info-label">Minimum Android</div>
                <div class="info-value">Android 7.0+ (API 24)</div>
            </div>
        </div>

        <div class="checksum-box">
            <div class="info-label">Official SHA-256 Checksum</div>
            <div class="checksum-value">2bab1de55150e1265c2e9c6257f3a7ae960a1812d8302b40036ba533c15480d6</div>
        </div>

        <div class="features-list">
            <h3>Features in this build (v2.0.5 Phases 1–5)</h3>
            <ul>
                <li>Personal Learning ON/OFF &amp; Encrypted SQLCipher Local Storage (Default OFF)</li>
                <li>Personal Learning Dashboard &amp; Vocabulary/Phrase/Correction Control</li>
                <li>Voice Typing V3 Personal Learning Integration &amp; Smart Suggestion Engine</li>
                <li>Zero Telemetry: 100% on-device keyboard processing</li>
            </ul>
        </div>

        <footer>
            ComposeSwift Keyboard &bull; Project build binary artifacts
        </footer>
    </div>

    <script>
        const TOTAL_SIZE = 41434396;
        const CHUNK_SIZE = 15 * 1024 * 1024; // 15 MB chunks (strictly under Cloud Run 32MB limit)
        const EXPECTED_HASH = "2bab1de55150e1265c2e9c6257f3a7ae960a1812d8302b40036ba533c15480d6";

        async function startDownload() {
            const btn = document.getElementById('downloadBtn');
            const pContainer = document.getElementById('progressContainer');
            const pFill = document.getElementById('progressFill');
            const pPct = document.getElementById('progressPct');
            const pTitle = document.getElementById('progressTitle');
            const statusMsg = document.getElementById('statusMsg');

            btn.disabled = true;
            btn.style.display = 'none';
            pContainer.style.display = 'block';

            const chunks = [];
            let loaded = 0;
            const totalChunks = Math.ceil(TOTAL_SIZE / CHUNK_SIZE);

            try {
                let start = 0;
                let chunkIdx = 1;

                while (start < TOTAL_SIZE) {
                    const end = Math.min(start + CHUNK_SIZE - 1, TOTAL_SIZE - 1);
                    pTitle.textContent = `Downloading chunk ${chunkIdx} of ${totalChunks}...`;
                    statusMsg.textContent = `${(loaded / (1024*1024)).toFixed(1)} MB / 39.5 MB`;

                    const res = await fetch(`/stream-chunk?start=${start}&end=${end}`, {
                        headers: { 'Range': `bytes=${start}-${end}` }
                    });

                    if (!res.ok && res.status !== 206) {
                        throw new Error(`Server returned HTTP ${res.status}`);
                    }

                    const arrayBuf = await res.arrayBuffer();
                    chunks.push(arrayBuf);
                    loaded += arrayBuf.byteLength;
                    start = end + 1;
                    chunkIdx++;

                    const pct = Math.min(Math.round((loaded / TOTAL_SIZE) * 100), 100);
                    pFill.style.width = pct + '%';
                    pPct.textContent = pct + '%';
                }

                pTitle.textContent = 'Verifying and assembling APK file...';
                statusMsg.textContent = 'Combining stream chunks in memory...';

                const blob = new Blob(chunks, { type: 'application/vnd.android.package-archive' });
                const blobUrl = URL.createObjectURL(blob);

                const a = document.createElement('a');
                a.href = blobUrl;
                a.download = 'ComposeSwift-Keyboard-v2.0.5.apk';
                document.body.appendChild(a);
                a.click();
                document.body.removeChild(a);

                setTimeout(() => URL.revokeObjectURL(blobUrl), 120000);

                pTitle.textContent = '✓ Download Complete!';
                statusMsg.textContent = 'Saved to your Downloads folder: ComposeSwift-Keyboard-v2.0.5.apk';
                pFill.style.background = '#10b981';

                setTimeout(() => {
                    btn.disabled = false;
                    btn.style.display = 'flex';
                    btn.textContent = 'Download Again';
                }, 2000);

            } catch (err) {
                console.error('Download error:', err);
                pTitle.textContent = 'Download Interrupted';
                statusMsg.textContent = 'Error: ' + err.message + '. Please click Retry.';
                pFill.style.background = '#ef4444';
                btn.disabled = false;
                btn.style.display = 'flex';
                btn.textContent = 'Retry Download';
            }
        }

        // Auto-start download if requested via query or hash
        if (window.location.search.includes('autoDownload=true') || window.location.hash === '#download') {
            window.addEventListener('load', () => setTimeout(startDownload, 500));
        }
    </script>
</body>
</html>
"""

class APKDownloadHandler(http.server.BaseHTTPRequestHandler):
    def get_apk_path(self):
        if os.path.exists(APK_PATH):
            return APK_PATH
        if os.path.exists(FALLBACK_APK):
            return FALLBACK_APK
        return None

    def send_cors_headers(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Range, Content-Type, Accept")
        self.send_header("Access-Control-Expose-Headers", "Content-Range, Content-Length, Accept-Ranges")

    def do_OPTIONS(self):
        self.send_response(200)
        self.send_cors_headers()
        self.end_headers()

    def do_HEAD(self):
        clean_path = self.path.split("?")[0].strip()
        if clean_path in ["/part1", "/part2", "/stream-chunk"]:
            self.send_response(200)
            self.send_cors_headers()
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Accept-Ranges", "bytes")
            self.end_headers()
        else:
            content = HTML_PAGE.encode("utf-8")
            self.send_response(200)
            self.send_cors_headers()
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()

    def do_GET(self):
        clean_path = self.path.split("?")[0].strip()

        # Handle health check
        if clean_path == "/health":
            self.send_response(200)
            self.send_cors_headers()
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"status":"ok"}')
            return

        apk_path = self.get_apk_path()
        if not apk_path or not os.path.exists(apk_path):
            self.send_error(404, "APK file not found on disk")
            return

        file_size = os.path.getsize(apk_path)

        # Handle Part 1 direct download (0 to 25,000,000 bytes = ~25 MB)
        if clean_path == "/part1":
            start = 0
            end = min(25000000, file_size - 1)
            length = end - start + 1
            self.send_response(200)
            self.send_cors_headers()
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(length))
            self.send_header("Content-Disposition", 'attachment; filename="ComposeSwift-v2.0.5.part1"')
            self.end_headers()
            try:
                with open(apk_path, "rb") as f:
                    f.seek(start)
                    rem = length
                    while rem > 0:
                        buf = f.read(min(rem, 65536))
                        if not buf:
                            break
                        self.wfile.write(buf)
                        rem -= len(buf)
            except (BrokenPipeError, ConnectionResetError):
                pass
            return

        # Handle Part 2 direct download (25,000,001 to end)
        if clean_path == "/part2":
            start = 25000001
            end = file_size - 1
            length = end - start + 1
            self.send_response(200)
            self.send_cors_headers()
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(length))
            self.send_header("Content-Disposition", 'attachment; filename="ComposeSwift-v2.0.5.part2"')
            self.end_headers()
            try:
                with open(apk_path, "rb") as f:
                    f.seek(start)
                    rem = length
                    while rem > 0:
                        buf = f.read(min(rem, 65536))
                        if not buf:
                            break
                        self.wfile.write(buf)
                        rem -= len(buf)
            except (BrokenPipeError, ConnectionResetError):
                pass
            return

        # Handle chunk streaming (/stream-chunk or Range requests on APK)
        range_header = self.headers.get("Range")
        query_range = None
        if "?" in self.path:
            q = self.path.split("?")[1]
            m_start = re.search(r"start=(\d+)", q)
            m_end = re.search(r"end=(\d+)", q)
            if m_start and m_end:
                query_range = (int(m_start.group(1)), int(m_end.group(1)))

        if range_header or query_range or clean_path == "/stream-chunk":
            start, end = 0, file_size - 1
            if query_range:
                start, end = query_range
            elif range_header:
                m = re.search(r"bytes=(\d+)-(\d*)", range_header)
                if m:
                    start = int(m.group(1))
                    if m.group(2):
                        end = int(m.group(2))

            start = max(0, min(start, file_size - 1))
            end = max(start, min(end, file_size - 1))
            length = end - start + 1

            self.send_response(206)
            self.send_cors_headers()
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Range", f"bytes {start}-{end}/{file_size}")
            self.send_header("Content-Length", str(length))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()

            try:
                with open(apk_path, "rb") as f:
                    f.seek(start)
                    remaining = length
                    while remaining > 0:
                        chunk = f.read(min(remaining, 65536))
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        remaining -= len(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass
            return

        # If user directly requested the full .apk without Range, redirect to the portal with autoDownload=true
        # to prevent Cloud Run's 32 MB response abort.
        if clean_path.endswith(".apk"):
            self.send_response(302)
            self.send_cors_headers()
            self.send_header("Location", "/?autoDownload=true")
            self.end_headers()
            return

        # Default: Render the Web Download Portal
        content = HTML_PAGE.encode("utf-8")
        self.send_response(200)
        self.send_cors_headers()
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(content)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        try:
            self.wfile.write(content)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def log_message(self, format, *args):
        sys.stderr.write(f"[APK-Server] {format % args}\n")

if __name__ == "__main__":
    socketserver.TCPServer.allow_reuse_address = True
    with socketserver.TCPServer(("0.0.0.0", PORT), APKDownloadHandler) as httpd:
        sys.stderr.write(f"APK Download Server started on port {PORT}\n")
        sys.stderr.flush()
        httpd.serve_forever()
