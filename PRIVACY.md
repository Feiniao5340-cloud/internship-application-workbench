# 发布与本地资料的边界

公开源码、源码压缩包与 Windows / macOS 便携安装包仅用于分发程序本体。姓名、联系方式、照片、教育经历、个人简历、求职方向、城市、公司黑名单、账号、Cookie、投递记录和模型凭证均不得放入仓库或发布附件。代码与测试中的示例均为虚构数据。

全新安装后，简历与求职偏好为空，日薪/月薪门槛不预设，实习僧补充条件未预选，每日定时、各平台自动投递及待确认自动放行默认全部关闭。每位使用者填写自己的信息、登录自己的账号并核对后再按需启用。

运行后产生的私有数据保存在以下本地目录，**请勿将使用过的整个文件夹打包分享给他人**：

- `app/data`（投递数据库 `workbench.db`、浏览器独立配置与 Cookie、BOSS 图片简历、模型临时运行目录与异常通知记录）
- `app/db`（兼容数据库）
- `config`（`launcher.json`、`manual-stop.flag` 以及 Linux 或 macOS 钥匙串不可用时的回退密钥文件 `api.key`）
- `logs`、`app/target`（运行日志与进程登记）
- `reports` / `outputs/日报`（生成的投递日报）

关于模型凭证存储：
- **通用 API 密钥**：Windows 使用当前登录用户的 DPAPI 加密写入 `config/launcher.json`；macOS 优先写入按工作目录隔离的系统钥匙串（Keychain，经 `security -i` 标准输入写入，不经过命令行参数），钥匙串不可用时回退到权限 `0600` 的 `config/api.key`；Linux 保存为权限 `0600` 的 `config/api.key`。任何情况下都不应分享 `config` 目录。
- **本机订阅工具 CLI**（Antigravity / Claude Code / Gemini / Codex / 自定义 CLI）：各自账号登录态由对应工具自行管理，工作台仅以只读文本方式调用，不读取也不复制其认证文件。

发布前应执行 `python tools/audit_release.py .`（可结合仓库外的 `--private-patterns` 私有规则文件）复核源码、脚本、压缩包与内嵌 JAR，并配合人工抽检。自动规则不能保证覆盖所有未知秘密格式；若意外泄露凭证，需立即撤回附件并在原服务商处吊销对应密钥。
