package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.jobs.JobMonitor
import io.muzimi.studio.shared.jobs.rememberJobEventIdStore
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.profile.ProfileRepository
import io.muzimi.studio.shared.profile.rememberPlatformProfileStorage
import io.muzimi.studio.shared.storage.LocalStore
import io.muzimi.studio.shared.storage.rememberLocalStore
import io.muzimi.studio.shared.upload.SharedIntake
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private enum class StudioTool { WORKBENCH, JOBS, PACKS, ANALYTICS }

private data class ReviewRoute(val draftKey: String?)

/**
 * V2 shared application entry: three top-level destinations (创作 / 作品库 / 选题) shared by
 * Android and Windows. Review queue/detail, settings and import are full-screen routes that hide
 * the home title and bottom navigation while active.
 */
@Composable
fun StudioApp(
    platform: StudioPlatform,
    foreground: StateFlow<Boolean>? = null,
    onDarkThemeChanged: ((Boolean) -> Unit)? = null,
) {
    val systemDark = isSystemInDarkTheme()
    var darkTheme by remember { mutableStateOf(systemDark) }
    var reduceMotion by remember { mutableStateOf(false) }
    var lowBandwidth by remember { mutableStateOf(false) }
    var glassEffects by remember { mutableStateOf(true) }
    var hapticsEnabled by remember { mutableStateOf(true) }
    var defaultUpscale by remember { mutableStateOf("none") }
    var defaultAntiflicker by remember { mutableStateOf("none") }
    val saveableStateHolder = rememberSaveableStateHolder()
    val localStore = rememberLocalStore()
    var prefsLoaded by remember { mutableStateOf(false) }
    SideEffect {
        onDarkThemeChanged?.invoke(darkTheme)
    }
    val storage = rememberPlatformProfileStorage()
    val manager = remember(storage) { ConnectionManager(ProfileRepository(storage)) }
    val jobCursorStore = rememberJobEventIdStore()
    val jobMonitor = remember(jobCursorStore) { JobMonitor(jobCursorStore) }
    val defaultForeground = remember { MutableStateFlow(true) }
    val isForeground by (foreground ?: defaultForeground).collectAsState()
    val connectionState by manager.state.collectAsState()
    val intake by SharedIntake.pending.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    var destination by remember { mutableStateOf(AppDestination.CREATE) }
    var tool by remember { mutableStateOf<StudioTool?>(null) }
    var reviewRoute by remember { mutableStateOf<ReviewRoute?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var importIdeaId by remember { mutableStateOf<String?>(null) }
    var importRevision by remember { mutableStateOf(0) }
    var ideaSourcePost by remember { mutableStateOf<String?>(null) }
    val serverMode = connectionState.mode as? ConnectionMode.Server

    LaunchedEffect(localStore) {
        darkTheme = localStore.getString("pref_dark_theme")?.toBooleanStrictOrNull() ?: systemDark
        reduceMotion = localStore.getString("pref_reduce_motion")?.toBooleanStrictOrNull() ?: false
        lowBandwidth = localStore.getString("pref_low_bandwidth")?.toBooleanStrictOrNull() ?: false
        glassEffects = localStore.getString("pref_glass_overlay")?.toBooleanStrictOrNull() ?: true
        hapticsEnabled = localStore.getString("pref_haptics")?.toBooleanStrictOrNull() ?: true
        val rawUpscale = localStore.getString("pref_import_upscale")
        val rawAntiflicker = localStore.getString("pref_import_antiflicker")
        val normalizedUpscale = normalizeImportUpscale(rawUpscale)
        val normalizedAntiflicker = normalizeImportAntiflicker(rawAntiflicker, normalizedUpscale)
        defaultUpscale = normalizedUpscale
        defaultAntiflicker = normalizedAntiflicker
        if (rawUpscale != null && rawUpscale != normalizedUpscale) {
            localStore.putString("pref_import_upscale", normalizedUpscale)
        }
        if (rawAntiflicker != null && rawAntiflicker != normalizedAntiflicker) {
            localStore.putString("pref_import_antiflicker", normalizedAntiflicker)
        }
        prefsLoaded = true
    }
    LaunchedEffect(localStore, connectionState.profiles) {
        connectionState.profiles.forEach { profile ->
            runCatching { migrateLegacyImportPreset(localStore, "import_preset_v1_${profile.id}") }
        }
    }
    LaunchedEffect(
        darkTheme,
        reduceMotion,
        lowBandwidth,
        glassEffects,
        hapticsEnabled,
        defaultUpscale,
        defaultAntiflicker,
        prefsLoaded,
    ) {
        if (!prefsLoaded) return@LaunchedEffect
        localStore.putString("pref_dark_theme", darkTheme.toString())
        localStore.putString("pref_reduce_motion", reduceMotion.toString())
        localStore.putString("pref_low_bandwidth", lowBandwidth.toString())
        localStore.putString("pref_glass_overlay", glassEffects.toString())
        localStore.putString("pref_haptics", hapticsEnabled.toString())
        localStore.putString("pref_import_upscale", defaultUpscale)
        localStore.putString("pref_import_antiflicker", defaultAntiflicker)
    }
    LaunchedEffect(intake) {
        if (intake.isNotEmpty()) {
            importIdeaId = null
            showImport = true
        }
    }
    LaunchedEffect(manager) {
        runCatching { manager.refreshProfiles() }
    }
    DisposableEffect(manager) {
        onDispose { manager.close() }
    }
    DisposableEffect(jobMonitor) {
        onDispose { jobMonitor.close() }
    }
    LaunchedEffect(isForeground) {
        jobMonitor.setForeground(isForeground)
    }
    LaunchedEffect(destination, tool, showSettings, reviewRoute) {
        jobMonitor.setJobsScreenVisible(tool == StudioTool.JOBS && !showSettings && reviewRoute == null)
    }
    LaunchedEffect(serverMode?.profileId, serverMode?.baseUrl, connectionState.isConnecting) {
        val client = if (serverMode != null && !connectionState.isConnecting) {
            manager.activeJobClient()
        } else {
            null
        }
        jobMonitor.updateConnection(client)
    }

    val openImport: (String?) -> Unit = { idea ->
        importIdeaId = idea
        importRevision++
        showImport = true
    }
    PlatformBackHandler(enabled = reviewRoute == null && !showSettings && !showImport && tool != null) {
        tool = null
    }
    PlatformBackHandler(enabled = reviewRoute == null && !showSettings && !showImport && tool == null && destination != AppDestination.CREATE) {
        destination = AppDestination.CREATE
    }

    StudioTheme(
        darkTheme = darkTheme,
        glassEnabled = glassEffects && !reduceMotion,
        reduceMotion = reduceMotion,
    ) {
        Box(modifier = Modifier.fillMaxSize().background(studioPalette().backgroundBottom)) {
            SpringRouteContent(
                routeKey = if (reviewRoute != null) "review" else "main",
                depth = if (reviewRoute != null) 1 else 0,
                reduceMotion = reduceMotion,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (reviewRoute != null) {
                    val route = reviewRoute
                    ReviewConsole(
                        platform = platform,
                        darkTheme = darkTheme,
                        onThemeToggle = { darkTheme = !darkTheme },
                        reduceMotion = reduceMotion,
                        onReduceMotionToggle = { reduceMotion = !reduceMotion },
                        manager = manager,
                        onOpenSettings = { showSettings = true },
                        onExit = { reviewRoute = null },
                        initialDraftKey = route?.draftKey,
                        lowBandwidth = lowBandwidth,
                        hapticsEnabled = hapticsEnabled,
                    )
                } else {
                    StudioNavigationShell(
                        platform = platform,
                        destination = destination,
                        onSelect = {
                            destination = it
                            tool = null
                        },
                        contentKey = tool?.let { "tool-${it.name}" } ?: "dest-${destination.name}",
                        contentDepth = if (tool != null) 1 else 0,
                    ) {
                        val activeTool = tool
                        val stateKey = activeTool?.let { "tool-${it.name}" } ?: "dest-${destination.name}"
                        saveableStateHolder.SaveableStateProvider(stateKey) {
                        when {
                        activeTool == StudioTool.WORKBENCH -> WorkbenchScreen(
                            platform = platform,
                            manager = manager,
                            darkTheme = darkTheme,
                            onThemeToggle = { darkTheme = !darkTheme },
                            onOpenSettings = { showSettings = true },
                            onJobAccepted = { jobId ->
                                jobMonitor.openDetail(jobId)
                                tool = StudioTool.JOBS
                            },
                        )
                        activeTool == StudioTool.JOBS -> TaskCenterScreen(
                            platform = platform,
                            monitor = jobMonitor,
                            darkTheme = darkTheme,
                            onThemeToggle = { darkTheme = !darkTheme },
                            onOpenSettings = { showSettings = true },
                        )
                        activeTool == StudioTool.PACKS -> PackLibraryScreen(
                            platform = platform,
                            manager = manager,
                            darkTheme = darkTheme,
                            onThemeToggle = { darkTheme = !darkTheme },
                            onOpenSettings = { showSettings = true },
                        )
                        activeTool == StudioTool.ANALYTICS -> AnalyticsScreen(
                            platform = platform,
                            manager = manager,
                            darkTheme = darkTheme,
                            onThemeToggle = { darkTheme = !darkTheme },
                            onOpenSettings = { showSettings = true },
                        )
                        else -> when (destination) {
                            AppDestination.CREATE -> CreateHome(
                                platform = platform,
                                manager = manager,
                                onOpenSettings = { showSettings = true },
                                onOpenReview = { key -> reviewRoute = ReviewRoute(key) },
                                onOpenImport = { openImport(null) },
                                onOpenJob = { jobId ->
                                    jobMonitor.openDetail(jobId)
                                    tool = StudioTool.JOBS
                                },
                                onOpenWorkbench = { tool = StudioTool.WORKBENCH },
                                onOpenTasks = { tool = StudioTool.JOBS },
                                onOpenPackLibrary = { tool = StudioTool.PACKS },
                                onOpenAnalytics = { tool = StudioTool.ANALYTICS },
                                refreshKey = importRevision,
                                lowBandwidth = lowBandwidth,
                            )
                            AppDestination.LIBRARY -> CollectionHub(
                                manager = manager,
                                onReview = { key -> reviewRoute = ReviewRoute(key) },
                                onPacks = { tool = StudioTool.PACKS },
                                onAnalytics = { tool = StudioTool.ANALYTICS },
                                onIdea = { publicationId ->
                                    ideaSourcePost = publicationId.takeIf { it.isNotBlank() }
                                    destination = AppDestination.IDEAS
                                    tool = null
                                },
                                onOpenSettings = { showSettings = true },
                            )
                            AppDestination.IDEAS -> IdeaBoard(
                                manager = manager,
                                sourcePost = ideaSourcePost,
                                onImport = { ideaId -> openImport(ideaId) },
                                onOpenSettings = { showSettings = true },
                            )
                        }
                    }
                    }
                }
                }
            }
            SpringOverlayRoute(
                visible = showImport,
                reduceMotion = reduceMotion,
                modifier = Modifier.fillMaxSize(),
            ) {
                androidx.compose.runtime.key(importRevision) {
                    ImportMaterialSheet(
                        manager = manager,
                        ideaId = importIdeaId,
                        defaultUpscale = defaultUpscale,
                        defaultAntiflicker = defaultAntiflicker,
                        onDismiss = {
                            showImport = false
                            importIdeaId = null
                            importRevision++
                        },
                        onWorkflowChanged = { importRevision++ },
                        onOpenJob = { jobId ->
                            showImport = false
                            importIdeaId = null
                            jobMonitor.openDetail(jobId)
                            tool = StudioTool.JOBS
                        },
                        onReview = { key ->
                            showImport = false
                            importIdeaId = null
                            reviewRoute = ReviewRoute(key)
                        },
                    )
                }
            }
            SpringOverlayRoute(
                visible = showSettings,
                reduceMotion = reduceMotion,
                modifier = Modifier.fillMaxSize(),
            ) {
                SettingsScreen(
                    manager = manager,
                    onClose = { showSettings = false },
                    preferences = {
                        StudioPreferences(
                            darkTheme = darkTheme,
                            onDarkThemeChange = { darkTheme = it },
                            reduceMotion = reduceMotion,
                            onReduceMotionChange = { reduceMotion = it },
                            lowBandwidth = lowBandwidth,
                            onLowBandwidthChange = { lowBandwidth = it },
                            glassEffects = glassEffects,
                            onGlassEffectsChange = { glassEffects = it },
                            hapticsEnabled = hapticsEnabled,
                            onHapticsEnabledChange = { hapticsEnabled = it },
                            defaultUpscale = defaultUpscale,
                            onDefaultUpscaleChange = { defaultUpscale = it },
                            defaultAntiflicker = defaultAntiflicker,
                            onDefaultAntiflickerChange = { defaultAntiflicker = it },
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun StudioPreferences(
    darkTheme: Boolean,
    onDarkThemeChange: (Boolean) -> Unit,
    reduceMotion: Boolean,
    onReduceMotionChange: (Boolean) -> Unit,
    lowBandwidth: Boolean,
    onLowBandwidthChange: (Boolean) -> Unit,
    glassEffects: Boolean,
    onGlassEffectsChange: (Boolean) -> Unit,
    hapticsEnabled: Boolean,
    onHapticsEnabledChange: (Boolean) -> Unit,
    defaultUpscale: String,
    onDefaultUpscaleChange: (String) -> Unit,
    defaultAntiflicker: String,
    onDefaultAntiflickerChange: (String) -> Unit,
) {
    val palette = studioPalette()
    SettingsGroup("外观和交互") {
        SettingsSwitchRow(
            title = "深色主题",
            detail = "雾白与深松绿双主题；按设备保存",
            checked = darkTheme,
            onCheckedChange = onDarkThemeChange,
            tag = "pref-dark-theme",
        )
        SettingsSwitchRow(
            title = "玻璃浮层",
            detail = "仅用于底部抽屉与浮层；减少动态效果时自动回退实色",
            checked = glassEffects,
            onCheckedChange = onGlassEffectsChange,
            tag = "pref-glass-overlay",
        )
        SettingsSwitchRow(
            title = "入档触感",
            detail = "越过编辑或退回档位时单次触感，带回滞避免连续振动",
            checked = hapticsEnabled,
            onCheckedChange = onHapticsEnabledChange,
            tag = "pref-haptics",
        )
        SettingsSwitchRow(
            title = "减少动态效果",
            detail = "去掉惯性装饰与大范围转场，保留直接操作",
            checked = reduceMotion,
            onCheckedChange = onReduceMotionChange,
            tag = "pref-reduce-motion",
        )
    }
    SettingsGroup("预览与流量") {
        SettingsSwitchRow(
            title = "低带宽预览",
            detail = "详情优先展示静态网格，按需才播放动态预览",
            checked = lowBandwidth,
            onCheckedChange = onLowBandwidthChange,
            tag = "pref-low-bandwidth",
        )
        Text(
            "上传使用可续传分片传输，未完成批次会按连接档案保存在本机；切换档案不会混用队列。",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
    SettingsGroup("制作预设") {
        SettingsChoiceRow(
            title = "超分",
            detail = "导入素材时的默认处理方式",
            options = ImportUpscaleOptions,
            selected = defaultUpscale,
            onSelect = { value ->
                val normalized = normalizeImportUpscale(value)
                onDefaultUpscaleChange(normalized)
                if (normalized == "none") onDefaultAntiflickerChange("none")
            },
            tagPrefix = "pref-upscale",
        )
        SettingsChoiceRow(
            title = "防闪烁",
            detail = if (defaultUpscale == "none") "视频转码时的默认处理方式（需先开启超分）" else "视频转码时的默认处理方式",
            options = ImportAntiflickerOptions,
            selected = defaultAntiflicker,
            onSelect = { value -> onDefaultAntiflickerChange(normalizeImportAntiflicker(value, defaultUpscale)) },
            tagPrefix = "pref-antiflicker",
            disabledValues = if (defaultUpscale == "none") setOf("hybrid_mc") else emptySet(),
        )
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = palette.textSecondary,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = palette.surface,
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = palette.textPrimary)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SettingsChoiceRow(
    title: String,
    detail: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    tagPrefix: String,
    disabledValues: Set<String> = emptySet(),
) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = palette.textPrimary)
        Text(detail, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEach { (value, label) ->
                val active = selected == value
                val disabled = value in disabledValues
                Text(
                    text = label,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (active && !disabled) palette.editFill else palette.surfaceSoft)
                        .clickable(enabled = !disabled, role = Role.RadioButton) { if (!disabled) onSelect(value) }
                        .testTag("$tagPrefix-$value")
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        disabled -> palette.textMuted.copy(alpha = 0.55f)
                        active -> palette.editContent
                        else -> palette.textSecondary
                    },
                )
            }
        }
    }
}
