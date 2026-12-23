# Muzimi2 Studio · Android 与 Windows 开发计划

**状态：Phase 1–10 已完成本地构建与隔离回归。** 真机与真实服务的验证范围见文末。双端运行说明见 [client/README.md](client/README.md)。

## 1. 已确认的设计

- 在现有仓库新增 `client/`，使用 Kotlin Multiplatform（KMP）与 Compose Multiplatform（CMP）。Android 优先，Windows 从第一阶段参与构建。共享模型、业务规则、审核状态与通用组件。媒体、凭据、文件选择及系统生命周期由平台适配。
- Android 以一加 Ace 6 为主要验收设备。采用 B 的浅色蓝紫大卡片和 C 的深色薄荷绿主题。审核台、贴纸库、工作台、任务为首批入口，数据中心接入后启用第五项。设置在右上角。Windows 采用队列、预览与操作三栏。
- 审核信息流展示静态缩略图。横拖有阻尼、轻微倾斜、邻卡跟随及回弹，纵滑优先。拖动只展示快捷入口。进入详情自动静音循环，支持连续浏览，返回保持队列位置。
- 默认严格模板，不调用 AI。可选润色允许指定段落自由发挥，锁定真实数据、画师、标签及链接。必须先看逐行差异，再保存选中的内容。
- 频道发布与贴纸包同步都先预检，再由用户明确二次确认。过期强发只放在高级入口并单独确认风险。任务前台实时跟踪，回到前台补查。
- 本地参考稿位于 `library/_inbox/Muzimi2-Studio-UI-v1/`，下文按 01–09 引用。它们是示意图，示例贴纸、统计数字和连接状态不进入生产数据。该目录不提交 Git。

## 2. 分工与硬约束

**架构师 / 监工（Codex）** 负责划分阶段、限定文件范围、审核设计与差异、运行构建和测试、定位失败原因、派发修复及记录结果。业务代码和测试实现都交给本地 Claude Code，监工不直接代写。

**实现方（本地 Claude Code，沿用已配置的 DeepSeek V4 Flash）** 每次仅处理一个阶段或一个明确的修复任务。由监工从仓库根目录通过 PowerShell 非交互调用。以下为派单格式，尖括号内容在派发时替换。

```powershell
& "C:\Users\ASUS\.local\bin\claude.exe" -p "阅读 ANDROID_PLAN.md 第 2、3 节及 Phase <编号>，遵守根与目标目录 AGENTS.md。仅修改 <文件范围>。参考 <契约及设计稿编号>，交付 <最小目标和测试>。禁止接触凭据、真实 Telegram 写入、修改 AGENTS.md、提交或推送。仅简报改动文件、验证结果和阻塞，勿输出长文件。" --permission-mode acceptEdits
```

- 失败时原命令追加失败任务、首个根因、相关文件和复现命令，要求最小修复。监工重跑失败项及阶段回归。命令异常、工具受限或测试未运行均不得记为通过。
- 禁止读取、复制、打印、记录或上传真实凭据、环境文件内容、登录会话与 Cookie。测试仅用合成数据、假 Token、隔离数据库和本地模拟服务。真实 Token 只允许最终用户在应用内输入并由系统安全存储。不得把 Token 放入 URL、日志或构建产物。
- 不改任何 `AGENTS.md`，不覆盖用户已有改动。后端仅用 `uv run` 及项目 Python 3.11，媒体工具依照 `docs/environment.md`。临时媒体放 `library/_inbox/`，不得将媒体、模型或生产数据库写进代码目录或提交到 Git。
- 构建、测试、演示均不得发起真实 Telegram 发布、同步或其他远端写入。计划确认只授权开始开发。任何真实远端写入仍须针对当次内容获得用户明确批准。

## 3. 契约与验收约定

**契约 A** 为 [README.md](README.md)、[docs/api.md](docs/api.md)、[docs/openapi.json](docs/openapi.json)。三份文档是现有后端的唯一接口依据，基线为 OpenAPI 3.1、32 个操作、53 个 Schema。未定义字段不猜测。遇到差异先记录、验证并统一契约，再依赖对应行为。鉴权、SSE、Range 与业务错误须结合接入指南检查，不能只依赖生成器。

**扩展 B** 仅用于后续新增能力。先列出与 A 的差异，定义请求、响应、错误、权限、迁移及测试，再同步实现 FastAPI、更新接入文档、重新导出 OpenAPI 并审查差异。保持现有接口向后兼容。模板库与运营统计当前均属扩展。涉及具体阶段时同时遵守对应目录的 `AGENTS.md`。

**执行位置** 为仓库根目录 PowerShell。Wrapper 位于 `client/`。本机 JDK 17 位于 `D:\Android\jdk17`，Android SDK 位于 `D:\CodeProgram\Projarm\Android\SDK`。仅设置当前进程环境或本地忽略配置。

每阶段开始前记录基线，结束时监工独立执行以下命令，另加本阶段专用命令。对新增未跟踪文件按路径审查，避免仅凭 diff 统计漏检。长输出只摘录失败任务、首个有效错误、定位及测试汇总。

```powershell
git status --short --untracked-files=all
git diff --stat
git diff --cached --stat
git diff --check
git diff --cached --check
& .\client\gradlew.bat -p client :shared:desktopTest :androidApp:assembleDebug :desktopApp:jar --console=plain
```

阶段验收记录包含范围、变更摘要、命令退出码、测试数量、产物路径与未验证项。首次运行和新增测试须检查报告，排除无测试、被跳过或错误筛选。需要真机或界面观察的项目单独记录，不能用编译成功代替。只做只读检查和构建，不自动提交。

## Phase 1 · 双端工程与工具链

- **目标模块**：`client/` Gradle Wrapper、版本目录、`:shared`（Android 与名为 desktop 的 JVM 目标）、`:androidApp`、`:desktopApp`（JVM），以及必要的构建忽略规则。此阶段不改后端。
- **参考**：契约 A 的启动与鉴权约束，设计稿 01、08。核实 JDK、SDK、ADB、依赖仓库及 Kotlin / Compose / AGP / Gradle 兼容组合，锁定版本并记录。
- **产物与通过条件**：双端最小启动页共用组件，一条真实共享测试，Android Debug APK、Windows 可运行窗口、构建说明和 SDK 定位方法。确认 Windows 能启动并关闭，APK 可生成。无真实网络访问、无业务功能。
- **专用验收命令**：

```powershell
$env:JAVA_HOME = 'D:\Android\jdk17'
& .\client\gradlew.bat -p client --version
& .\client\gradlew.bat -p client :shared:desktopTest --tests '*BootstrapTest' :androidApp:assembleDebug :desktopApp:jar
Get-ChildItem -LiteralPath client/androidApp/build/outputs/apk/debug -Filter *.apk
& .\client\gradlew.bat -p client :desktopApp:run
```

## Phase 2 · 共享设计系统与弹性审核原型

- **目标模块**：`shared` 的主题、通用组件、审核队列与导航，Android 手势、Windows 自适应三栏。
- **参考**：契约 A 的 `DraftSummary`、状态机与媒体字段，设计稿 01、02、08、09。
- **产物与通过条件**：用隔离示例数据完成深浅色、静态卡片、拖动回弹、快捷入口、详情转场与连续浏览。覆盖六种状态及独立过期标志。验证纵横手势冲突、减少动画、手势中断及无障碍按钮。任何滑动都不写入。真机核查回弹与滚动手感，桌面核查缩放与键盘操作。
- **专用验收命令**：

```powershell
& .\client\gradlew.bat -p client :shared:desktopTest --tests '*ReviewGestureTest' :androidApp:connectedDebugAndroidTest
& .\client\gradlew.bat -p client :desktopApp:run
```

## Phase 3 · 接口客户端、连接档案与媒体验证

- **目标模块**：`shared` 的契约生成、Ktor、仓储和缓存，Android / Windows 的安全存储、播放器、图片加载与设置页。
- **参考**：契约 A，重点为 `docs/api.md` 第 2、4.1、4.5 节，设计稿 01、02、07。
- **产物与通过条件**：从仓库静态 OpenAPI 生成并编译可共享的 DTO，隔离动态 JSON，特殊流式响应单独适配。核验公开 health、受保护 status、401、仅向可信同源附加 Bearer、切换档案隔离缓存及取消旧请求。Android 使用 Keystore 与 Media3，Windows 选用系统安全存储并先验证播放器。模拟服务实测 MP4、VP9 WebM、PNG、Range 206、416 恢复、ETag 更新及 401。单独记录 Alpha 透明效果和关键帧降级结果。
- **专用验收命令**（本阶段提供 `verifyApiContract` 校验生成结果与契约漂移）：

```powershell
& .\client\gradlew.bat -p client :shared:verifyApiContract :shared:desktopTest --tests '*ApiContractTest' --tests '*MediaRangeTest'
& .\client\gradlew.bat -p client :androidApp:connectedDebugAndroidTest :desktopApp:test
```

## Phase 4 · 审核发布 MVP

- **目标模块**：共享草稿队列、详情、文案预览、提交与退回、手工编辑、发布门禁，双端审核工作区。
- **参考**：契约 A 的审核状态机、`docs/api.md` 第 4.2、5.2 节及 `DraftPublishResponse`，设计稿 01–03、08。
- **产物与通过条件**：分页筛选、HTML 效果与源码、单选退回范围、失败恢复。先刷新详情检查 `is_stale` 和修订，再以 `execute=false`、`confirm=false` 预检。核对目标、媒体与文案，最终确认才发送双 true。变化时作废确认。409 分清过期与重复发布，强发需独立风险确认及重新预检。超时先核对记录，禁止离线排队或自动重发。模拟服务断言取消、双击、401、409、切服均无意外写入。
- **专用验收命令**：

```powershell
& .\client\gradlew.bat -p client :shared:desktopTest --tests '*DraftReviewTest' --tests '*PublishGateTest'
& .\client\gradlew.bat -p client :androidApp:connectedDebugAndroidTest :desktopApp:test
```

## Phase 5 · 任务中心与前后台恢复

- **目标模块**：共享 JobMonitor、任务仓储、任务列表与日志、平台生命周期。
- **参考**：契约 A 的 `/status`、`/jobs` 及 `docs/api.md` 第 4.4 节，设计稿 05、07。
- **产物与通过条件**：按服务器和任务持久化最后处理的事件 ID。前台有限并发订阅，支持 15 秒心跳、退避重连、Last-Event-ID 重放去重、终态核对、回前台补查和协作取消。显示 GPU 忙碌、无总数进度及重启中断。断网保留最后状态，401 停止重连。不承诺后台常驻。
- **专用验收命令**：

```powershell
& .\client\gradlew.bat -p client :shared:desktopTest --tests '*JobMonitorTest' --tests '*SseReplayTest'
& .\client\gradlew.bat -p client :androidApp:connectedDebugAndroidTest
```

## Phase 6 · 模板、AI 差异与定向重建

- **目标模块**：共享文案编辑器、历史记录、预览重建，后端模板服务与隔离测试。先完成现有接口路径，再扩展模板库。
- **参考**：契约 A 的 reject、revise-copy、copy、revisions、events、rebuild-preview，扩展 B，`draft/AGENTS.md`，设计稿 02–04、09。
- **产物与通过条件**：标准、极简、合集模板按真实元数据填充，严格模式零模型调用。润色时退回使用 `auto_revise=false`，预览显式 `apply=false`。比较原稿与候选稿、校验锁定字段。用户确认后核对当前版本并通过 PUT copy 保存所见文本，禁止重新生成替代。历史回滚后复查预览。置顶与排除互斥，重建返回 202，跟踪任务并刷新媒体。后端测试用假模型，不调用外部服务。
- **专用验收命令**（新增模板测试及契约导出检查由本阶段交付）：

```powershell
uv run pytest -q tests/test_server_templates.py tests/test_server_review_and_publish.py tests/test_openapi_contract.py
& .\client\gradlew.bat -p client :shared:verifyApiContract :shared:desktopTest --tests '*DraftRevisionTest' --tests '*TemplateTest'
```

## Phase 7 · 贴纸库、标签与远端同步

- **目标模块**：共享贴纸包与贴纸仓储、排序及标签编辑器、同步确认与 CSV 下载。
- **参考**：契约 A 的 `docs/api.md` 第 4.3、4.5 节，`pack/AGENTS.md`，设计稿 04、07。
- **产物与通过条件**：兼容 planned、synced 及未知状态。批量保存标题、封面、顺序、Emoji、关键词和排除项，处理 `stale_draft_keys`。单贴纸标签与预览选图分开。同步先检查 valid 和警告，再二次确认。HTTP 200 携带 job 仅表示入队，终态成功才显示完成。模拟服务验证重复提交保护及失败恢复。
- **专用验收命令**：

```powershell
& .\client\gradlew.bat -p client :shared:desktopTest --tests '*PackEditorTest' --tests '*PackSyncGateTest'
& .\client\gradlew.bat -p client :androidApp:connectedDebugAndroidTest :desktopApp:test
```

## Phase 8 · 上传与五阶段生产工作台

- **目标模块**：平台文件选择、共享流式 multipart、生产表单与任务衔接。
- **参考**：契约 A 的 `docs/api.md` 第 4.4、5.1 节和上传、流水线请求 Schema。按涉及范围读 collect、convert、pack、draft 目录的 `AGENTS.md`。设计稿 05。
- **产物与通过条件**：Android 相册与系统文件选择器、Windows 文件多选。GIF、图片和 ZIP 单文件上限 50 MiB。验证空文件、超限、重复、部分失败、集合与分类入库。区分传输进度、HTTP 200 入库结果及可选 convert_job。采集、转码、打标、编包、出稿分别建任务，严格按契约开放参数，不虚构断点续传或全流程串联。
- **专用验收命令**：

```powershell
& .\client\gradlew.bat -p client :shared:desktopTest --tests '*CollectUploadTest' --tests '*PipelineTest'
& .\client\gradlew.bat -p client :androidApp:connectedDebugAndroidTest :desktopApp:test
```

## Phase 9 · 频道、贴纸包与单张贴纸数据

- **目标模块**：后端统计来源适配、快照、聚合及只读建议，双端数据中心。
- **参考**：契约 A 仅覆盖本地生产统计。运营指标遵循扩展 B，设计稿 06。先核实合法来源、权限、可关联标识、时间窗口与累计值含义，再确定可交付指标。
- **产物与通过条件**：优先支持可验证的脱敏统计导入、去重和历史快照。按频道、包、单张贴纸展示来源、时间及缺失状态。不能取得的数据标明不可用，禁止填零或假装已自动采集。AI 建议附可核查依据，不改变排序、封面或发布状态。无可用来源时仅验收模拟数据路径，真实接入保持未验证。
- **专用验收命令**（本阶段新增统计测试）：

```powershell
uv run pytest -q tests/test_server_analytics.py tests/test_openapi_contract.py
& .\client\gradlew.bat -p client :shared:verifyApiContract :shared:desktopTest --tests '*AnalyticsTest'
```

## Phase 10 · 双端回归与本地交付

- **目标模块**：Android 与 Windows 打包、回归测试、运行及排障说明。
- **参考**：最新契约 A 与已验收的扩展 B，设计稿 01–09，前九阶段验收记录。
- **产物与通过条件**：可安装 Android 调试 APK、Windows 本地应用目录、双端运行指南与未验证项清单。全流程使用隔离数据，检查一加 Ace 6 与 Windows 的缩放、深色、手势、播放器、断网恢复、模板及远端写入门禁。检查产物无密钥、用户缓存或生产媒体。不开启自动发布，不上传安装包。
- **专用验收命令**：

```powershell
& .\client\gradlew.bat -p client clean
& .\client\gradlew.bat -p client :shared:verifyApiContract :shared:desktopTest :androidApp:assembleDebug :androidApp:lintDebug :androidApp:connectedDebugAndroidTest :desktopApp:test :desktopApp:createDistributable
uv run pytest -q tests/test_server_auth_and_media.py tests/test_server_collect_upload.py tests/test_server_jobs_and_pipeline.py tests/test_server_packs.py tests/test_server_review_and_publish.py tests/test_server_templates.py tests/test_server_analytics.py tests/test_openapi_contract.py
git status --short --untracked-files=all
git diff --stat
git diff --check
```

## 监工验收记录

| 阶段 | 本机验收结果 |
| --- | --- |
| 1 | Android APK 与 Windows 窗口启动通过。一加 Ace 6 完成初次安装和启动，后续真机结果见下文。 |
| 2 | 11 项共享测试、3 项 Android 仪器测试通过，复核浅色、深色及详情页。 |
| 3 | 32 个操作、53 个 Schema 通过契约校验。23 项 JVM 测试、5 项 Android 仪器测试通过。Windows 使用受限临时下载及 FFmpeg 解码。WebM 透明通道显示效果待实机复核。 |
| 4 | 40 项 JVM 测试、5 项 Android 仪器测试通过，发布仅使用模拟服务。 |
| 5 | 54 项 JVM 测试、5 项 Android 仪器测试通过。后端原有 20 项模拟测试通过。 |
| 6 | 63 项 JVM 测试先通过原有改稿路径。增加模板预览后，33 个操作、56 个 Schema 通过校验，68 项 JVM 测试、5 项 Android 仪器测试及 31 项后端测试通过。 |
| 7 | 79 项 JVM 测试、5 项 Android 仪器测试通过，修复预检与包 ID 的绑定。同步只使用模拟响应。 |
| 8 | 87 项 JVM 测试、5 项 Android 仪器测试通过。上传和各阶段任务使用合成数据验证。 |
| 9 | 94 项 JVM 测试、5 项 Android 仪器测试、43 项后端测试通过。基线 32 条路径及 53 个 Schema 保持不变，新增 4 条路径、13 个 Schema。统计来源为脱敏快照导入，AI 使用假模型回归。 |
| 10 | 干净构建、Android Lint、Windows createDistributable 成功。最终 94 项 JVM、8 项 Android 仪器及 43 项后端测试通过。Windows 打包程序窗口响应正常，退出码 0。Git 差异检查通过。 |

本机 JDK 17 和 Android SDK 已确认可用。Gradle UTP 的 gRPC 端口绑定失败后，常规回归改用 `pwsh.exe -NoProfile -File .\client\tools\verify.ps1`。脚本在构建后检查专用 AVD `MuzimiStudio35` 和序列号 `emulator-5584`，通过 ADB 安装调试包和测试包，并用 AndroidJUnitRunner 执行同一套仪器测试。日志在 `client/.gradle/verify.log` 和 `client/.gradle/instrument.log`。真机离线后不再向其安装。

### 本地交付物与验证边界

- Android 调试包位于 `client/androidApp/build/outputs/apk/debug/androidApp-debug.apk`。Windows 应用目录位于 `client/desktopApp/build/compose/binaries/main/app/Muzimi2 Studio/`。本次将完整目录的 226 个文件另打包为 `client/desktopApp/build/Muzimi2-Studio-Windows.zip`。解压后运行同名 EXE，保留旁边的 app 和 runtime 目录。视频预览另需本机 FFmpeg。
- APK、应用 JAR 与 Windows 目录逐项检查文件名，未匹配测试素材、生产库、模型、私钥或本地配置路径。构建产物在忽略目录中，执行 clean 前如需保留此版应先另存。
- Android Lint 0 错误、14 条警告，其中 13 条涉及依赖和构建插件版本，1 条为备份兼容性提示。清单已设置 allowBackup=false 和 fullBackupContent=false，并为 Android 12 以上排除云备份和设备迁移。未隐藏 Lint 提示。
- 未用生产配置联调局域网、Tailscale 或反向代理。未验证真实模型输出、透明 WebM 的实机合成效果、真实频道或贴纸统计。未向 Telegram 发布、同步或上传。合成夹具已参与测试，生成脚本在本机只验证了已有文件的跳过行为。

### 一加 Ace 6 真机复测

- 设备为 PLQ110，Android 16，1272 × 2800。保留应用数据覆盖安装，在示例模式验证五个导航入口、筛选、卡片拖动、详情滚动及返回。
- 发现系统浅色时切到应用深色主题，状态栏图标仍为黑色。修复 Android 系统栏图标同步并补主题切换断言，真机复核深色截图通过。修复版单次冷启动 627 ms。复跑 94 项 JVM 和 8 项专用模拟器测试均通过。
- 用 InstallerX 安装测试组件，核对手机和本机的主包、测试包 SHA-256 均一致。通过 AndroidJUnitRunner 在真机执行 8 项仪器测试，全部通过，耗时 9.468 秒。记录见 `client/.gradle/ace6-instrument.log`。媒体来自手机回环模拟服务，覆盖鉴权、Range、401、416、MP4 与 WebM 播放器就绪、静音与循环配置。
- 已清理手机上的测试组件与临时 APK，保留并启动修复版主程序。最终 APK SHA-256 为 `5C404C3D6441473E953D31976059473DD15645CA6A0EAB4BBEDF2F7CC80B9096`。
