# 来源、许可证与运行时

工作台基于 https://github.com/loks666/get_jobs 改造，保留 `get_jobs/LICENSE` 中的 PolyForm Noncommercial 1.0.0 与 Required Notice。分发成品时许可证位于根目录 `LICENSE`；分享、修改和分发须遵守对应条款，不得将整个项目改标为 MIT。

岗位语义分类思路参考 https://github.com/yeatssc/boss-auto-apply ，版本说明与 MIT 许可文本保存在 `get_jobs/third-party`（成品包内为 `third-party`）。

Windows 与 macOS 便携成品均附带由 Eclipse Temurin JDK 21 通过 `jlink` 生成的精简运行时，保留 `runtime/java/legal` 与 `NOTICE`。对应源码与发行版本可从 https://adoptium.net/ 及 https://github.com/adoptium/temurin21-binaries 获取，实际版本见 `runtime/java/release`，分发时须遵循 GPLv2 with Classpath Exception 许可要求。

Node.js 运行时版本记录在 `release-manifest.json`，对应 MIT 许可保存在 `runtime/node/LICENSE`，源码位于 https://github.com/nodejs/node 。

浏览器驱动来自 Patchright / Playwright，完整许可与声明保存在 `driver/package`；Java 第三方依赖（包括 Spring Boot、SQLite JDBC、PDFBox、JNA 等）许可随依赖 JAR 保留，完整依赖清单见 `get_jobs/build.gradle.kts`。成品包未捆绑 Chrome/Edge 浏览器、任何第三方 AI CLI 工具（Antigravity / Claude / Gemini / Codex）、用户账号会话或模型额度。

JNA 5.17.0 用于 Windows 后台窗口控制，许可与来源见 `get_jobs/third-party/jna`。本文件为技术来源清单，不构成独立法务意见，公开发布或超出非商业范围前请自行核对上游条款。
