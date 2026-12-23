# Muzimi2 Studio V2 客户端 · Android / Windows

面向 `@muzimi2` 贴纸生产与审核流程的 Kotlin Multiplatform（KMP）+ Compose Multiplatform（CMP）客户端，覆盖 Android 与 Windows 桌面端。双端共用三入口导航（创作 / 作品库 / 选题），默认进入隔离的本地示例模式；连接服务器后使用真实接口，所有远端写入均先预检、再由用户明确二次确认，默认不自动发布。审核详情、设置与导入使用全屏路由，进入详情后隐藏首页标题和底部导航。

## 模块与目录

```text
client/
├── shared/       # KMP 共享模块：Android + 名为 desktop 的 JVM 目标
│   └── src/
│       ├── commonMain/kotlin/io/muzimi/studio/shared/
│       │   ├── contract/   # 契约模型映射与状态
│       │   ├── review/     # 审核状态机、示例数据、发布门禁、模板与差异/修订
│       │   ├── gesture/    # 纯函数手势状态机
│       │   ├── net/        # 路由、Base URL 策略、Ktor 客户端与错误模型
│       │   ├── media/      # 媒体路径策略、受控 MediaSession、播放与解码
│       │   ├── profile/    # 多连接档案、安全存储接口、连接管理器
│       │   ├── jobs/       # 任务中心、SSE 解析/去重/重连与事件游标
│       │   ├── pack/       # 贴纸库编辑、标签、CSV 与同步门禁
│       │   ├── upload/     # 上传策略、流式 multipart、可续传分片传输与选择器
│       │   ├── workflow/   # 批次模型、自动制作批次去重与选题关联
│       │   ├── storage/    # 非敏感本机键值存储（外观偏好、续传队列）
│       │   ├── pipeline/   # 采集/转码/打标/编包/出稿五阶段表单
│       │   ├── analytics/  # 运营统计只读查询、导入校验与建议
│       │   └── ui/         # 三入口导航、创作首页、作品库、选题、审核详情、设置与工具页
│       ├── androidMain/    # Android Keystore、OkHttp、Media3 ExoPlayer 适配
│       ├── desktopMain/    # Windows DPAPI/JNA、OkHttp、ffmpeg 管道适配
│       └── desktopTest/    # 共享 JVM 测试
├── androidApp/   # Android 应用壳、资源与 Compose 仪器测试
├── desktopApp/   # Windows 桌面应用壳（窗口标题 Muzimi2 Studio）
├── tools/        # verify.ps1 与 fixtures.ps1
├── gradle/       # Gradle Wrapper 与 libs.versions.toml
└── README.md
```

## 锁定版本

| 组件 | 版本 | 说明 |
| :--- | :--- | :--- |
| Gradle | 8.14.3 | Wrapper 锁定，需 JDK 17 |
| Android Gradle Plugin | 8.10.1 | compileSdk / targetSdk 36，minSdk 26 |
| Kotlin | 2.1.21 | KMP、Android、JVM、Compose 与 serialization 插件统一版本 |
| Compose Multiplatform | 1.8.2 | 共享 UI；桌面端 `desktop` JVM 目标 |
| Ktor Client | 3.1.3 | `core` / `okhttp` / `content-negotiation` / `kotlinx-json` / `mock`（测试） |
| kotlinx.serialization | 1.8.1 | 生成 DTO、动态 `JsonElement`/`JsonObject` 字段 |
| kotlinx.coroutines | 1.10.1 | 连接任务、SSE、取消与状态流 |
| JNA / jna-platform | 5.16.0 | Windows DPAPI (`Crypt32Util`) |
| Android Media3 | 1.6.1 | `media3-exoplayer` / `media3-ui` / `media3-datasource-okhttp` |
| OkHttp / MockWebServer | 4.12.0 | 受控媒体客户端与 Android 仪器测试本地回环服务 |
| Android 测试 | runner 1.6.2 / ext-junit 1.2.1 / ui-test 1.8.2 | `connectedDebugAndroidTest` |

`JAVA_HOME` 示例：`D:\Android\jdk17`。若未设置 `ANDROID_HOME`，可在本机创建被忽略的 `client/local.properties` 指向 Android SDK；不要写入任何凭据。

## 功能现状

- **三入口与创作首页**：Android 底栏与 Windows 侧栏共用 创作 / 作品库 / 选题 三入口，右上角进入独立设置页。创作首页提供素材导入主入口，按“待你确认 / 正在制作 / 需要处理 / 草稿已就绪”展示批次；没有待办时不显示空分区，失败项给出“补充画师 / 电脑离线 / 重新制作预览”等下一步提示并保留取消/重试/任务日志入口，同时可进入工作台、任务中心、贴纸库与数据中心。
- **导入与自动批次**：Android 支持相册、系统文件选择器与分享菜单，Windows 支持多选、拖放与剪贴板粘贴。上传改走 `/api/v1/transfers` 可续传分片接口：本地 SHA-256、暂停后按连接档案持久化传输 ID 与偏移，重新选择同一批素材可续传；完成后创建批次并自动关联选题。批次创建前查询同批贴纸是否已有批次，网络/超时等不确定结果只刷新核对、绝不重复创建；选题关联失败只重试关联，不重建批次。导入成功会按服务器档案记住分类与画质预设。
- **审核台与发布门禁**：双端审核台、卡片手势与阻尼回弹、详情连续浏览、六种状态及独立过期标志；进入审核详情独占屏幕、不显示首页标题与导航栏。服务器模式分页筛选、HTML 预览/源码、编辑、退回、提交与发布。发布前刷新详情检查 `is_stale` 与修订，先以 `execute=false`、`confirm=false` 预检，再在用户明确确认后携带一次性 `preflight_id` 发送双 true；变化作废确认，409 区分过期与重复发布，预检失效可重新预检；结果 `uncertain`、超时或响应异常均锁定禁止自动重试并提示核对作品档案；强发需独立风险确认并重新预检。
- **任务中心**：按服务器和任务持久化最后事件 ID；前台有限并发订阅 SSE，支持 15 秒心跳、退避重连、`Last-Event-ID` 重放去重、终态核对、回前台补查与协作取消；显示 GPU 忙碌、无总数进度和重启中断；断网保留最后状态，401 停止重连，不承诺后台常驻。
- **模板、润色与重建**：严格模板零模型调用；可选润色允许指定段落自由发挥，锁定真实数据、画师、标签与链接；先看逐行差异再保存选中内容；预览 `apply=false`，保存 `PUT copy` 前核对当前版本；支持历史回滚复查与重建预览（202 入队后跟踪任务）。
- **贴纸库与同步**：兼容 `planned`、`synced` 与未知状态；批量保存标题、封面、顺序、Emoji、关键词与排除项；单贴纸标签与预览选图分离；同步先检查 valid 与警告再二次确认并携带一次性 `preflight_id`，HTTP 200 携带 job 仅表示入队，终态成功才显示完成；不确定终态锁定禁止自动重试；支持 CSV 导出与 `stale_draft_keys`。
- **作品库与选题**：作品库按日期列出发布记录，支持搜索与 已发布/待核对/全部 筛选；打开历史记录展示当时的媒体、文案快照、贴纸包、消息链接与待核对状态，可整理为选题或打开当前草稿。选题支持 想做/制作中/已完成、搜索、优先级、反馈来源、关联发布记录与关联新批次，并可从选题直接发起导入。
- **上传与五阶段工作台**：Android 相册/系统文件选择器与 Windows 多选；GIF、图片、ZIP 单文件上限 50 MiB；区分传输进度、HTTP 200 入库结果与可选 `convert_job`；采集、转码、打标、编包、出稿分别建任务，严格按契约开放参数，不虚构断点续传或全流程串联。
- **数据中心**：仅展示当前连接档案返回的聚合统计快照，不展示示例数字、不自动抓取、不把缺失值填成 0；支持脱敏统计导入、去重、历史快照查询与只读建议。规则建议不调用模型；AI 建议需手动同意，只发送聚合值与允许的证据 ID，失败或证据越界时回落规则建议，且不改变排序、封面或发布状态。
- **连接与安全**：多连接档案；非敏感档案与密文分离，Android 使用 Keystore AES-256-GCM，Windows 使用 DPAPI，别名/熵绑定 `profileId + canonicalUrl`；改地址不沿用旧令牌。主地址仅允许回环或私网，可另配远程 HTTPS 地址并分别保存不同设备令牌；保存/测试时核实两端为同一服务实例，自动连接仅在主地址网络失败时尝试 HTTPS 且不重试写入。界面不回显已存令牌，代码不记录令牌；Bearer 只附加到契约要求鉴权的同源请求，令牌不进入 URL、日志或错误文本。明文 HTTP 仅允许回环或用户显式开启的局域网私网。
- **媒体与低带宽**：受控同源 `/api/v1/media/...` 与发布档案 `/api/v1/publications/.../media/...` 请求，支持 Range 206/ETag/`If-Range`，416 自动去 Range/ETag 重试一次，401 明确反馈，响应体按 50 MiB（视频）/12 MiB（图片）限制。列表与首页只加载静态缩略图；设置中的“低带宽预览”使详情优先显示静态网格，按需再播放动态媒体。Android 使用 Media3 ExoPlayer；Windows 通过受控下载到私有临时文件后交给外部 ffmpeg 解码 MJPEG 帧。图片经 Skia/BitmapFactory 解码；动态预览默认静音循环。
- **桌面本机后端与托盘**：Windows 桌面端提供“桌面”菜单与托盘图标，可启动/停止本次使用的本机后端（固定 `127.0.0.1:8000`、私有管道控制、不加载 `.env`、不接管其他进程）；托盘默认常驻，关闭或最小化时隐藏到托盘，退出时等待本端后端停止。外观/减少动态/低带宽与续传队列按设备保存在本机非敏感存储。

## 契约与扩展 B

- 依据为仓库根 `README.md`、`docs/api.md`、`docs/openapi.json`。当前静态契约为 OpenAPI 3.1，共 **53 个操作、76 个 Schema**（基线契约 + 模板、统计、V2 批次 `/workflows`、可续传 `/transfers`、选题 `/ideas` 与发布档案 `/publications`）。
- `:shared:generateApiDtos` 从 `docs/openapi.json` 生成 `io.muzimi.studio.shared.api.generated` 下的 `@Serializable` DTO，内联对象自动加前缀，动态字段使用 `JsonObject`/`JsonElement`。
- `:shared:verifyApiContract` 校验操作路径/方法/鉴权标记、Schema 字段清单、生成字段与 OpenAPI 无漂移、必需 DTO 已存在、`contract/DraftSummary.kt` 字段完整，以及生成 DTO 已随 `compileKotlinDesktop` 编译。
- **扩展 B 流程**：先列出与契约 A 的差异，定义请求/响应/错误/权限/迁移与测试；同步实现 FastAPI、更新接入文档、重新导出 OpenAPI 并审查差异；保持现有接口向后兼容。未定义字段不猜测；接入前先核对鉴权、SSE、Range 与业务错误。

## 双端构建与运行

在仓库根目录执行（PowerShell）：

```powershell
$env:JAVA_HOME = 'D:\Android\jdk17'
$env:ANDROID_HOME = 'D:\CodeProgram\Projarm\Android\SDK'

# 版本与契约校验
& .\client\gradlew.bat -p client --version
& .\client\gradlew.bat -p client :shared:verifyApiContract

# 共享 JVM 测试、Android 构建与 lint
& .\client\gradlew.bat -p client :shared:desktopTest :androidApp:assembleDebug :androidApp:lintDebug

# Windows 桌面测试、运行与本地应用目录
& .\client\gradlew.bat -p client :desktopApp:test
& .\client\gradlew.bat -p client :desktopApp:run
& .\client\gradlew.bat -p client :desktopApp:createDistributable

# 最终阶段回归命令（需要专用模拟器在线）
& .\client\gradlew.bat -p client clean
& .\client\gradlew.bat -p client :shared:verifyApiContract :shared:desktopTest :androidApp:assembleDebug :androidApp:lintDebug :androidApp:connectedDebugAndroidTest :desktopApp:test :desktopApp:createDistributable
```

主要产物：

- 生成 DTO：`client/shared/build/generated/api/commonMain/kotlin/io/muzimi/studio/shared/api/generated/ApiDtos.kt`
- 共享测试报告：`client/shared/build/test-results/desktopTest/`
- Android Debug APK：`client/androidApp/build/outputs/apk/debug/androidApp-debug.apk`
- Android 仪器测试报告：`client/androidApp/build/reports/androidTests/connected/`
- 桌面 JAR：`client/desktopApp/build/libs/`
- Windows 本地应用目录：`client/desktopApp/build/compose/binaries/main/app/Muzimi2 Studio/`（`packageName` 固定为 `Muzimi2 Studio`）

Windows 打包在 `desktopApp/build.gradle.kts` 中显式包含 jlink 模块：`java.base`、`java.desktop`、`java.logging`、`java.management`、`java.naming`、`java.net.http`、`java.prefs`、`java.xml`、`jdk.crypto.ec`、`jdk.localedata`、`jdk.unsupported`，覆盖 Compose/Skia、Ktor/OkHttp、JNA/DPAPI 与 Windows TLS。依赖已缓存时可追加 `--offline`。

## 专用模拟器与 verify.ps1

- 专用 AVD 名为 `MuzimiStudio35`，验收序列号为 `emulator-5584`；需先手动启动模拟器并保持在线。
- Gradle UTP 若出现 gRPC 端口绑定失败，常规回归改用：

```powershell
pwsh.exe -NoProfile -File .\client\tools\verify.ps1
```

脚本无参数，按进程作用域解析 JDK 17 与 Android SDK（环境变量优先，回退本机固定路径），严格校验 `emulator-5584` 的 AVD 名为 `MuzimiStudio35`，然后执行 `:shared:verifyApiContract`、`:shared:desktopTest`、`:androidApp:assembleDebug`、`:androidApp:assembleDebugAndroidTest`、`:desktopApp:jar`、`:desktopApp:test`，通过 ADB 安装调试包与测试包，并用 `AndroidJUnitRunner` 运行同一套仪器测试。日志写入 `client/.gradle/verify.log` 和 `client/.gradle/instrument.log`。真机离线后不要向其安装，脚本也不会代劳启动模拟器。不要修改 `verify.ps1`。

## Windows 外部 ffmpeg

应用不内置或打包 ffmpeg。Windows 动态视频预览与 `MediaDecodeSmokeTest` 需要本机可用的 `ffmpeg.exe`，查找顺序为：

1. 环境变量 `MUZIMI_FFMPEG` 指向的可执行文件；
2. `PATH` 中的 `ffmpeg.exe`；
3. `%LOCALAPPDATA%\Microsoft\WinGet\Links\ffmpeg.exe`；
4. 仓库向上最多四层目录中的 `tools/ffmpeg/bin/ffmpeg.exe`。

播放器只把受控下载后的私有本地临时文件路径传给 ffmpeg，不把 URL 或令牌放入命令行；临时文件在释放时删除。Windows 动态预览通过 MJPEG 管道输出，Alpha 会被压平为不透明背景；静态 PNG 由 Skia 解码保留透明通道。Android 端 WebM VP9 Alpha 取决于设备解码器与 `PlayerView` 表面合成，需真机复核。

## 测试夹具

合成夹具脚本（只写入 `library/_inbox/muzimi-fixtures/`，不覆盖已有文件）：

```powershell
pwsh.exe -NoProfile -File .\client\tools\fixtures.ps1
```

脚本使用 ffmpeg 生成固定文件名 `preview_grid.mp4`、`sample.webm`、`preview_grid.png`：`preview_grid.mp4` 为 320×240、15 fps、1.8 s 的 H.264 MP4；`sample.webm` 为 320×240、15 fps、1.8 s 的 VP9 Alpha WebM；`preview_grid.png` 为 320×240 RGBA PNG。夹具仅用于本地测试，`androidApp` 的 `androidTest` 构建通过 assets 引用该目录，不进入正式 APK，也不提交 Git。若文件已存在，脚本会跳过而不是覆盖。

## 数据中心导入示例

数据中心接受脱敏聚合 JSON，不包含原始记录、用户标识、凭据、文件路径或 SQL。字段要求：`source` 仅 `manual_import`/`user_export`/`mock_fixture`；`entity_type` 为 `channel`/`pack`/`sticker`；`semantics` 为 `cumulative` 或 `interval`；时间必须为显式 UTC（`Z` 或 `+00:00`）；缺失指标用 `null`，显式 `0` 才表示 0；单次最多 1000 条。示例：

```json
{
  "snapshots": [
    {
      "source": "manual_import",
      "entity_type": "channel",
      "entity_key": "@example_channel",
      "semantics": "cumulative",
      "captured_at_utc": "2026-01-01T00:00:00Z",
      "metrics": {
        "subscribers": 1200,
        "views": 34000,
        "reactions": null,
        "shares": null
      }
    },
    {
      "source": "manual_import",
      "entity_type": "pack",
      "entity_key": "example_pack",
      "semantics": "interval",
      "captured_at_utc": "2026-01-02T00:00:00Z",
      "window_start_utc": "2026-01-01T00:00:00Z",
      "window_end_utc": "2026-01-02T00:00:00Z",
      "metrics": {
        "views": 120,
        "installs": null,
        "sends": 8,
        "shares": null
      }
    }
  ]
}
```

粘贴后可本地解析并预览，再经确认才提交导入；批内重复但指标不同会提示冲突，服务端以 409 整体回滚。

## 回归测试覆盖

- **共享 JVM 测试**（`desktopTest`）：`BootstrapTest`、`ReviewQueueTest`、`ReviewGestureTest`、`ApiContractTest`、`MediaRangeTest`、`MediaDecodeSmokeTest`、`DraftReviewTest`、`PublishGateTest`、`JobMonitorTest`、`SseReplayTest`、`DraftRevisionTest`、`TemplateTest`、`PackEditorTest`、`PackSyncGateTest`、`CollectUploadTest`、`PipelineTest`、`AnalyticsTest`、`ResumableUploadTest`（暂停续传/偏移冲突/完成结果未知核对）、`WorkflowDedupeTest`（批次去重与关联失败不重建）、`DualAddressConnectionTest`（LAN/HTTPS 双令牌、回退与实例校验）、`V2ApprovalGateTest`（一次性预检 ID 透传、uncertain 锁定与过期预检）。共 110 项，均使用模拟服务或隔离数据。
- **Android 仪器测试**（`androidTest`，共 8 项）：`ReviewConsoleInstrumentedTest`（审核队列与详情返回）、`MediaPlaybackTest`（本地回环 MockWebServer + 夹具的认证、Range、416、401 与 ExoPlayer 播放）、`Phase10RegressionInstrumentedTest`（三入口导航、创作首页、示例模式无远端写入控件与本地编辑/退回提示、设置与主题切换；不读取或保存真实连接配置）。
- `MediaDecodeSmokeTest` 依赖本机 ffmpeg 与固定夹具；`MediaPlaybackTest` 依赖夹具 assets。缺失时会明确失败，需先运行 `fixtures.ps1` 并确认 ffmpeg 可用。

## 故障排查

- **找不到 JDK / Gradle 版本不符**：设置当前进程 `JAVA_HOME=D:\Android\jdk17`；Gradle 8.14 与 AGP 8.10 需要 JDK 17。
- **找不到 Android SDK**：设置 `ANDROID_HOME`/`ANDROID_SDK_ROOT`，或创建被忽略的 `client/local.properties`；不要把令牌、Cookie 或 `.env` 内容写入任何构建配置。
- **UTP 报 gRPC 端口绑定失败**：改用 `verify.ps1`，由 ADB 直接运行 `AndroidJUnitRunner`。
- **`verify.ps1` 报 AVD 名称或序列号不符**：确认启动的是 `MuzimiStudio35` 且在线序列号为 `emulator-5584`。
- **仪器测试缺少夹具**：运行 `fixtures.ps1`；不要手动覆盖已有夹具，也不要把 `library/` 提交到 Git。
- **Windows 视频预览失败或解码测试失败**：安装 ffmpeg 或设置 `MUZIMI_FFMPEG`；静态 PNG 可正常显示时优先检查 ffmpeg 路径与版本。
- **401 / 416 / 明文地址被拒**：核对令牌、同源 Base URL、反向代理前缀与局域网 HTTP 开关；416 会按设计去掉 Range/ETag 重试一次，401 需在设置中更新令牌。
- **`createDistributable` 运行时报缺少 TLS/JNA 模块**：确认未删改 `desktopApp/build.gradle.kts` 的 jlink 模块清单，并使用 JDK 17 构建。
- **依赖下载不可用**：确认仓库缓存完整后可追加 `--offline`；不要用全局 `pip`/`conda` 替代项目环境。

## 未验证事项与边界

- 构建、测试、GUI 启动与双端本机验收结果详见根 `ANDROID_PLAN.md` 验收记录。
- 一加 Ace 6 真机上的缩放、深色、手势回弹与滚动手感、断网恢复、播放器与 Android WebM VP9 Alpha 透明效果需真机复核；专用模拟器通过不等同于真机手感确认。
- Windows `createDistributable` 生成的本地应用目录需实际启动核查缩放、键盘操作、深色主题与外部 ffmpeg 预览；动态预览 Alpha 压平属已知限制。
- 打包产物需人工检查不含密钥、用户缓存或生产媒体；代码不打包 `library/`、`.env` 或生产数据库。
- 所有频道发布、贴纸包同步等远端写入仅用隔离/模拟服务验证，未执行任何真实 Telegram 发布、同步或上传；真实远端写入仍需针对当次内容获得用户明确批准。云主机/远程执行器部署、对象存储与真实跨网双地址联调未验证。
- V2 真机分享菜单、Windows 拖放/剪贴板导入与托盘常驻仅通过编译与代码路径检查，未在真实一加 Ace 6 / Windows 桌面会话做人工手感与系统集成复核。
- 运营统计真实数据源接入未验证；当前验证范围为脱敏手工导入与模拟数据路径，不宣称自动采集任何不可得数据或填零。
- 不提供自动发布、后台常驻或安装包上传。
