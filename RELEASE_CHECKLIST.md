# v2.3（2.3.0）发布准备与检查清单

当前版本为 **v2.3.0** 跨平台便携发布版，支持 Windows x64、macOS arm64、macOS x64 三端独立构建。安装与运行目录彼此隔离，不携带作者个人资料、浏览器会话或模型凭证。数据边界见 [PRIVACY.md](PRIVACY.md)。

## 已完成核验项

- **跨平台零运行环境依赖**：内置 `jlink` JDK 21、Node 与 Patchright 浏览器驱动；排除未使用的 193 MB Playwright `driver-bundle` 及废弃前端静态文件，大幅缩减安装包体积；macOS 全部脚本改用包内 Node，不依赖 Xcode CLT 或 `python3`。
- **三模式求职适配与安全默认态**：内置「实习 / 校招全职 / 社招全职」一键切换与三套独立预设；初始状态资料为空、定时关闭、自动发送关闭、待确认自动放行关闭、各平台未验收。
- **通用模型热切换与代理适配**：支持通用 API（OpenAI 兼容 / Anthropic / Gemini / 本地 Ollama 或代理）以及 5 种本机订阅 CLI（Antigravity / Claude / Gemini / Codex / 自定义命令）；Windows 使用当前用户 DPAPI（支持加解密），macOS 使用目录隔离 Keychain（`security -i` 管道传参，不暴露命令行参数）；双端自动探测本机系统代理。
- **零抢焦点与看门狗加固**：默认无界面 Headless Chrome 后台运行，支持一键弹出可见浏览器过登录/验证码；看门狗同时适配 Windows Chrome/Edge 与中英文 locale 的 macOS/Linux，并清理残留锁文件。
- **自定义定时、内置日报与安全收口**：后端彻底移除 `17点`/`200份`/`2026-11-01` 硬编码；内置跨平台 Java 日报接口与网页预览；CORS 收紧至回环地址并关闭无关 Actuator 端点。
- **自动化测试与审计**：全量 Java 单元测试、Python 日报/守护测试、PowerShell 5.1 语法与 BOM 检查、macOS 脚本 LF 检查及 `tools/audit_release.py`（覆盖源码、脚本与 JAR 内嵌物）全部通过。

## 公开分发前仍需人工确认

1. 仅上传 GitHub Actions 生成的原始三端压缩包与 `.sha256` 校验文件，以及已审计的 Git 源码标签，不要打包本地运行目录或日志。
2. 至少在干净的 Windows 与 macOS 电脑上各走一遍：解压启动 → 网页配置模型并自检 → 导入简历 → 登录目标平台 → 只筛选一轮 → 手动试投一条验收。
3. 保留 `LICENSE`（PolyForm Noncommercial 1.0.0）与 `THIRD_PARTY.md` 中的全部上游声明，不以 MIT 覆盖上游非商业条款。
