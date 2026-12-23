## Context｜目标与边界
把现有五个工具入口改成「选图 → 自动制作 → 挑选发布 → 记录反馈」。保留 Android / Windows 共用的 Compose 客户端和 Windows 电脑上的 FastAPI、SQLite、RTX 4060 与素材库。手机不增加 VPN；家中优先直连，外出用 HTTPS，华为云只作为可选 FRP 中转，不部署业务后端、模型或数据库。

按下面顺序在现有工作区增量实施，先交付能操作的主流程，再补齐常驻和远程能力。保留当前未提交修改及已有工具，不修改 `AGENTS.md`，不提交或推送。

### 1. 先做可操作的新版界面
- 以已给出的六屏概念稿为基准，重构 `client/shared/src/commonMain/kotlin/io/muzimi/studio/shared/ui/` 下的 `StudioApp.kt`、`AppNavigation.kt`、`StudioTheme.kt`。一级导航只留创作、作品库、选题；任务、数据、分阶段工具改为二级入口。每个入口保持滚动和编辑状态。Windows 复用业务状态，使用侧栏和分栏。
- 创作首页突出导入、待确认、正在制作。复用 `WorkbenchScreen.kt` 的文件选择器、`CollectUploadController` 和 `JobMonitor`。修改 `ReviewConsole.kt`、`ReviewDetail.kt`：详情隐藏一级导航和重复标题，固定底部审核栏，明确区分包内选图和预览选图。
- 将 `SettingsScreen.kt` 扩展为独立设置页，持久保存主题、玻璃、触感、减少动效、预览流量、连接与制作预设。高级参数沿用 `PipelineForms.kt` 校验；不能生效的能力不显示为已开启。
- 扩展 `gesture/ReviewGestureController.kt` 的中断与方向锁定机制，做折叠大标题、跟手切页、三档抽屉、越界渐进阻力、速度预测和弹簧回弹。入档触感有滞回，避免连续振动。玻璃仅用于浮层，提供低开销回退。手势不触发发布或同步。

### 2. 电脑自动处理到草稿
- 在 `server/db.py`、`server/jobs.py`、`server/services/pipeline_service.py`、`server/routers/jobs.py` 和 `server/schemas.py` 增加批次、逐项状态、配置快照及阶段检查点。复用现有作业、SSE 和单 GPU 执行队列，按明确素材 ID 和清单执行，不按同名角色混入旧素材。以实际逐项结果判断成功；重启仅恢复可安全重做的步骤。
- 复用 `collect/manual_ingest.py`、现有分类模板、转码、标签、`pack/batch_pack.py` 和 `draft/publish.py`。先暂存、核对双哈希，再按可信来源、别名、模板及已确认参考素材分组。未知角色或画师集中补充，不凭画风署名，不用 Emoji 模型冒充身份识别。可靠分组独立继续。提供电脑超分、关闭超分、质量预设；静图与视频分别校验，未支持的格式明确提示，不伪造成功。
- 新接口同步 `docs/api.md`、`docs/openapi.json` 和客户端生成模型。手机退出后电脑继续制作，失败项可单独重试，保留手动工具。

### 3. 作品库、反馈选题和发布保护
- 作品库支持已发布、草稿、素材检索。发布时保存不可变的清单、媒体、文案及消息引用；旧记录无法还原的部分明确标注。新增手记、反馈转选题、优先级、关联原帖、制作批次与完成记录，复用已有统计来源，不假设 Bot 可以读取全部历史反馈。
- 保留 `review/PublishGate.kt`、`pack/PackSyncGate.kt`，在 `server/services/review_service.py`、`pack_service.py` 强化服务端校验：同步与发布分别预检、逐次明确确认，绑定目标及内容版本；网络切换、内容变化后作废确认。超时持久标记待核对，后台、重启和自动重试都不能再次发送。

### 4. 双地址连接、低带宽与常驻
- 扩展 `profile/ConnectionManager.kt`、`ProfileRepository` 和设置页，一个电脑档案绑定经用户授权的局域网与远程 HTTPS 地址。复用 `ApiBaseUrl`、`MediaUrlPolicy` 的同源和重定向限制。只对已验证的同一服务切换，认证失败不降级；缓存、请求和上传状态按服务隔离。
- `server/config.py`、`auth.py` 和启动入口增加远程模式，即便隧道转发到回环地址，也必须鉴权。提供设备授权与撤销、Windows 常驻/托盘入口和不含真实配置的 FRP + HTTPS 部署样例。默认不启用公网转发或自启动。
- `server/routers/media.py` 和客户端媒体层按需加载缩略图、缓存与 Range 预览，支持断点上传和离线暂存。模拟 2 Mbit/s 链路测试；不让媒体加载阻塞界面转场。

### 5. 验证与交付
- 使用 `uv run pytest` 和隔离临时库，复用 `tests/test_server_packs.py` 等测试夹具。覆盖混合批次、相似素材、重启恢复、断点续传、旧确认失效、模拟发布超时和反馈关联。只使用合成数据、模拟 Telegram 及模拟外部服务。
- 使用 `client/gradlew.bat -p client :shared:verifyApiContract :shared:desktopTest :androidApp:assembleDebug :androidApp:lintDebug :desktopApp:test :desktopApp:createDistributable`，在可用的专用模拟器上运行 `client/tools/verify.ps1`。检查新导航、状态保留、反向拖动、弱网切换与双击保护。真机触感、帧时间和现有 VPN 下的真实中转单列验收，不能用构建成功代替。
- 交付可运行构建、操作说明和验证结果。**这次仅实施本地开发和隔离验证**；不读取实际凭据，不动现有 VPN、云实例、防火墙、域名或生产库，不安装系统服务，不执行真实 Telegram 写入。实际对公网开放和真机安装另行确认。