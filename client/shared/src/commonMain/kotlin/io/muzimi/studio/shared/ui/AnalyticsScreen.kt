package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.analytics.ANALYTICS_IMPORT_SAMPLE_JSON
import io.muzimi.studio.shared.analytics.AnalyticsContract
import io.muzimi.studio.shared.analytics.AnalyticsController
import io.muzimi.studio.shared.analytics.AnalyticsState
import io.muzimi.studio.shared.analytics.ImportOutcome
import io.muzimi.studio.shared.analytics.ImportParseResult
import io.muzimi.studio.shared.analytics.analyticsAiFallbackNotice
import io.muzimi.studio.shared.analytics.analyticsAiStatusLabel
import io.muzimi.studio.shared.analytics.analyticsEntityTypeLabel
import io.muzimi.studio.shared.analytics.analyticsSemanticsShort
import io.muzimi.studio.shared.analytics.analyticsSourceLabel
import io.muzimi.studio.shared.analytics.analyticsSuggestionModeLabel
import io.muzimi.studio.shared.analytics.analyticsSuggestionOriginLabel
import io.muzimi.studio.shared.analytics.analyticsWindowLabel
import io.muzimi.studio.shared.analytics.metricCells
import io.muzimi.studio.shared.api.generated.AnalyticsEntityAggregate
import io.muzimi.studio.shared.api.generated.AnalyticsQueryResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSnapshotOut
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestResponse
import io.muzimi.studio.shared.api.generated.AnalyticsSuggestion
import io.muzimi.studio.shared.net.AnalyticsQuery
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import kotlinx.coroutines.launch

@Composable
fun AnalyticsScreen(
    platform: StudioPlatform,
    manager: ConnectionManager,
    darkTheme: Boolean,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val connectionState by manager.state.collectAsState()
    val serverMode = connectionState.mode as? ConnectionMode.Server
    val profileId = serverMode?.profileId
    val controller = remember { AnalyticsController() }
    val rawState by controller.state.collectAsState()
    val state = if (profileId != null && rawState.profileId == profileId) {
        rawState
    } else {
        AnalyticsState(profileId = profileId)
    }
    var rawJson by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ImportParseResult.Valid?>(null) }
    var parseError by remember { mutableStateOf<String?>(null) }
    var localNotice by remember { mutableStateOf<String?>(null) }
    var showImportConfirm by remember { mutableStateOf(false) }
    var showAiConsent by remember { mutableStateOf(false) }
    var filterEntityType by remember { mutableStateOf<String?>(null) }
    var filterSource by remember { mutableStateOf<String?>(null) }
    var filterSemantics by remember { mutableStateOf<String?>(null) }
    var entityKeyInput by remember { mutableStateOf("") }
    var fromInput by remember { mutableStateOf("") }
    var toInput by remember { mutableStateOf("") }

    fun currentQuery(): AnalyticsQuery = AnalyticsQuery(
        entityType = filterEntityType,
        entityKey = entityKeyInput.trim().ifEmpty { null },
        source = filterSource,
        semantics = filterSemantics,
        fromUtc = fromInput.trim().ifEmpty { null },
        toUtc = toInput.trim().ifEmpty { null },
        limit = 100,
        offset = 0,
    )

    fun resetLocalState() {
        rawJson = ""
        preview = null
        parseError = null
        localNotice = null
        showImportConfirm = false
        showAiConsent = false
        filterEntityType = null
        filterSource = null
        filterSemantics = null
        entityKeyInput = ""
        fromInput = ""
        toInput = ""
    }

    LaunchedEffect(profileId, connectionState.isConnecting) {
        resetLocalState()
        if (profileId == null || connectionState.isConnecting) {
            controller.invalidate()
        } else {
            val client = manager.activeAnalyticsClient()
            controller.updateClient(client)
            if (client != null) controller.refresh()
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(palette.backgroundTop, palette.backgroundBottom)),
            ),
    ) {
        val wide = maxWidth >= 900.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            AnalyticsHeader(
                profileLabel = serverMode?.profileName,
                darkTheme = darkTheme,
                loading = state.loading,
                onRefresh = {
                    scope.launch { controller.refresh(currentQuery()) }
                },
                onThemeToggle = onThemeToggle,
                onOpenSettings = onOpenSettings,
            )
            if (serverMode == null) {
                OfflineAnalyticsBody(
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = if (wide) 1080.dp else 720.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AnalyticsNotices(state = state, localNotice = localNotice, parseError = parseError)
                        FilterCard(
                            entityType = filterEntityType,
                            source = filterSource,
                            semantics = filterSemantics,
                            entityKey = entityKeyInput,
                            fromUtc = fromInput,
                            toUtc = toInput,
                            loading = state.loading,
                            onEntityType = { filterEntityType = it },
                            onSource = { filterSource = it },
                            onSemantics = { filterSemantics = it },
                            onEntityKey = { entityKeyInput = it },
                            onFromUtc = { fromInput = it },
                            onToUtc = { toInput = it },
                            onApply = { scope.launch { controller.refresh(currentQuery()) } },
                            onReset = {
                                filterEntityType = null
                                filterSource = null
                                filterSemantics = null
                                entityKeyInput = ""
                                fromInput = ""
                                toInput = ""
                                scope.launch {
                                    controller.refresh(
                                        AnalyticsQuery(limit = 100, offset = 0),
                                    )
                                }
                            },
                        )
                        AnalyticsDataSection(state = state)
                        ImportCard(
                            rawJson = rawJson,
                            preview = preview,
                            parseError = parseError,
                            importing = state.importing,
                            onRawChange = {
                                rawJson = it
                                preview = null
                                parseError = null
                            },
                            onCopySample = {
                                clipboard.setText(AnnotatedString(ANALYTICS_IMPORT_SAMPLE_JSON))
                                localNotice = "已复制合规格式示例到剪贴板；输入框保持为空，不会预填任何示例数据"
                            },
                            onParse = {
                                when (val result = controller.previewImport(rawJson)) {
                                    is ImportParseResult.Valid -> {
                                        preview = result
                                        parseError = null
                                        localNotice = null
                                    }
                                    is ImportParseResult.Invalid -> {
                                        preview = null
                                        parseError = result.message
                                    }
                                }
                            },
                            onClear = {
                                rawJson = ""
                                preview = null
                                parseError = null
                                localNotice = null
                                controller.clearImportFeedback()
                            },
                            onRequestConfirm = { showImportConfirm = true },
                        )
                        SuggestionCardSection(
                            state = state,
                            suggesting = state.suggesting,
                            onRules = {
                                scope.launch {
                                    controller.requestSuggestions(
                                        useAi = false,
                                        entityType = filterEntityType,
                                        entityKey = entityKeyInput.trim().ifEmpty { null },
                                        source = filterSource,
                                    )
                                }
                            },
                            onRequestAi = { showAiConsent = true },
                        )
                    }
                }
            }
        }
    }

    val pending = preview
    if (showImportConfirm && pending != null) {
        ImportConfirmDialog(
            preview = pending,
            importing = state.importing,
            onDismiss = { showImportConfirm = false },
            onConfirm = {
                showImportConfirm = false
                scope.launch {
                    when (val outcome = controller.importSnapshots(pending.request, confirmed = true)) {
                        is ImportOutcome.Imported -> controller.refresh(currentQuery())
                        is ImportOutcome.Conflict -> Unit
                        is ImportOutcome.Failed -> Unit
                        ImportOutcome.NoClient -> Unit
                        ImportOutcome.NotConfirmed -> Unit
                    }
                }
            },
        )
    }
    if (showAiConsent) {
        AiConsentDialog(
            onDismiss = { showAiConsent = false },
            onConfirm = {
                showAiConsent = false
                scope.launch {
                    controller.requestSuggestions(
                        useAi = true,
                        entityType = filterEntityType,
                        entityKey = entityKeyInput.trim().ifEmpty { null },
                        source = filterSource,
                        aiConsent = true,
                    )
                }
            },
        )
    }
}

@Composable
private fun AnalyticsHeader(
    profileLabel: String?,
    darkTheme: Boolean,
    loading: Boolean,
    onRefresh: () -> Unit,
    onThemeToggle: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val palette = studioPalette()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "数据中心",
                    style = MaterialTheme.typography.headlineSmall,
                    color = palette.textPrimary,
                )
                Spacer(Modifier.width(8.dp))
                if (profileLabel != null) ServerBadge() else SampleBadge()
            }
            Text(
                text = profileLabel?.let { "服务器：$it" } ?: "未连接服务器",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = onRefresh, enabled = profileLabel != null && !loading) {
            Text(if (loading) "刷新中…" else "刷新")
        }
        TextButton(onClick = onThemeToggle) { Text(if (darkTheme) "浅色" else "深色") }
        TextButton(onClick = onOpenSettings) { Text("设置") }
    }
}

@Composable
private fun OfflineAnalyticsBody(
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "连接服务器后使用数据中心",
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "数据中心只展示当前连接档案返回的聚合统计快照，不展示示例数字、不自动抓取，也不把缺失值填成 0。",
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textSecondary,
        )
        Spacer(Modifier.height(12.dp))
        Button(onClick = onOpenSettings) { Text("打开连接设置") }
    }
}

@Composable
private fun AnalyticsNotices(
    state: AnalyticsState,
    localNotice: String?,
    parseError: String?,
) {
    val palette = studioPalette()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        state.error?.takeIf { it.isNotBlank() }?.let {
            NoticeSurface(
                text = if (state.unauthorized) "已停止刷新：$it" else it,
                fill = if (state.unauthorized) palette.dangerFill else palette.warningFill,
                content = if (state.unauthorized) palette.dangerContent else palette.warningContent,
            )
        }
        state.importError?.takeIf { it.isNotBlank() }?.let {
            NoticeSurface(
                text = if (state.importConflict) "冲突提示：$it" else it,
                fill = palette.dangerFill,
                content = palette.dangerContent,
            )
        }
        state.importNotice?.takeIf { it.isNotBlank() }?.let {
            NoticeSurface(text = it, fill = palette.successFill, content = palette.successContent)
        }
        state.suggestionError?.takeIf { it.isNotBlank() }?.let {
            NoticeSurface(text = it, fill = palette.dangerFill, content = palette.dangerContent)
        }
        parseError?.takeIf { it.isNotBlank() }?.let {
            NoticeSurface(text = it, fill = palette.dangerFill, content = palette.dangerContent)
        }
        localNotice?.takeIf { it.isNotBlank() }?.let {
            NoticeSurface(text = it, fill = palette.surfaceSoft, content = palette.textSecondary)
        }
    }
}

@Composable
private fun NoticeSurface(
    text: String,
    fill: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = fill,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            style = MaterialTheme.typography.labelMedium,
            color = content,
        )
    }
}

@Composable
private fun FilterCard(
    entityType: String?,
    source: String?,
    semantics: String?,
    entityKey: String,
    fromUtc: String,
    toUtc: String,
    loading: Boolean,
    onEntityType: (String?) -> Unit,
    onSource: (String?) -> Unit,
    onSemantics: (String?) -> Unit,
    onEntityKey: (String) -> Unit,
    onFromUtc: (String) -> Unit,
    onToUtc: (String) -> Unit,
    onApply: () -> Unit,
    onReset: () -> Unit,
) {
    val palette = studioPalette()
    val entityOptions = listOf<String?>(null) + AnalyticsContract.entityTypes
    val entityLabels = entityOptions.map { if (it == null) "全部类型" else analyticsEntityTypeLabel(it) }
    val sourceOptions = listOf<String?>(null) + AnalyticsContract.sources
    val sourceLabels = sourceOptions.map { if (it == null) "全部来源" else analyticsSourceLabel(it) }
    val semanticsOptions = listOf<String?>(null) + AnalyticsContract.semantics
    val semanticsLabels = semanticsOptions.map {
        when (it) {
            null -> "全部语义"
            "cumulative" -> "累计 cumulative"
            "interval" -> "区间 interval"
            else -> it
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "筛选条件（来源 / 时间窗口 / 累计与区间）",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = palette.textPrimary,
            )
            TaskFilterRow(
                labels = entityLabels,
                selectedIndex = entityOptions.indexOf(entityType),
                onSelect = { onEntityType(entityOptions[it]) },
            )
            TaskFilterRow(
                labels = sourceLabels,
                selectedIndex = sourceOptions.indexOf(source),
                onSelect = { onSource(sourceOptions[it]) },
            )
            TaskFilterRow(
                labels = semanticsLabels,
                selectedIndex = semanticsOptions.indexOf(semantics),
                onSelect = { onSemantics(semanticsOptions[it]) },
            )
            OutlinedTextField(
                value = entityKey,
                onValueChange = onEntityKey,
                modifier = Modifier.fillMaxWidth().testTag("analytics-entity-key"),
                singleLine = true,
                label = { Text("实体键 entity_key（如 @muzimi2 / 包短名 / 贴纸 ID）") },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = fromUtc,
                    onValueChange = onFromUtc,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("from_utc（采集时间起）") },
                )
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(
                    value = toUtc,
                    onValueChange = onToUtc,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("to_utc（采集时间止）") },
                )
            }
            Text(
                text = "时间仅接受显式 UTC（Z 或 +00:00），筛选针对 captured_at_utc。累计快照无窗口；区间快照需 window_start_utc < window_end_utc。",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onApply, enabled = !loading) {
                    Text(if (loading) "加载中…" else "应用筛选并查询")
                }
                TextButton(onClick = onReset, enabled = !loading) { Text("重置筛选") }
            }
        }
    }
}

@Composable
private fun AnalyticsDataSection(state: AnalyticsState) {
    val palette = studioPalette()
    val result = state.result
    if (state.loading && result == null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(modifier = Modifier.width(20.dp), color = palette.primary)
            Spacer(Modifier.width(8.dp))
            Text("正在加载统计数据…", style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
        }
        return
    }
    if (result == null) return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "本次查询（generated_at_utc=${result.generatedAtUtc} · 共 ${result.total} 条 · 当前 ${result.items.size} 条 · limit=${result.limit} offset=${result.offset}）",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
        )
        if (result.items.isEmpty() && result.entities.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = palette.surface,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "暂无匹配的统计快照",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.textPrimary,
                    )
                    Text(
                        text = "没有来源数据时不会填零、不会自动抓取，也不会生成假指标或假装已采集。可在下方粘贴脱敏聚合 JSON 导入，或调整筛选条件。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                    )
                }
            }
        }
        if (result.entities.isNotEmpty()) {
            SectionTitle("按实体聚合（${result.entities.size}）")
            result.entities.forEach { entity ->
                EntityAggregateCard(entity)
            }
        }
        if (result.suggestions.isNotEmpty()) {
            SectionTitle("查询返回的规则建议（只读）")
            result.suggestions.forEach { suggestion ->
                SuggestionItem(suggestion)
            }
        }
        if (result.items.isNotEmpty()) {
            SectionTitle("历史快照（${result.items.size} 条，最新在前）")
            result.items.forEach { snapshot ->
                SnapshotHistoryCard(snapshot)
            }
        }
        if (result.items.isEmpty() && result.total > 0) {
            Text(
                text = "当前分页没有快照；请调整 offset/limit 后重试。",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    val palette = studioPalette()
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = palette.textPrimary,
    )
}

@Composable
private fun EntityAggregateCard(entity: AnalyticsEntityAggregate) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "${analyticsEntityTypeLabel(entity.entityType)} · ${entity.entityKey}",
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            Text(
                text = "来源：${entity.sources.joinToString("、") { "${analyticsSourceLabel(it)}（$it）" }.ifBlank { "缺失（无来源）" }} · " +
                    "快照 ${entity.snapshotCount} 条 · 最新采集 ${entity.latestCapturedAtUtc ?: "缺失（null）"}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
            )
            SemanticsBlock(
                title = "累计快照（cumulative · 截至采集时刻总值）",
                snapshot = entity.latestCumulative,
                emptyText = "无累计快照（缺失，不显示为 0）",
            )
            SemanticsBlock(
                title = "区间快照（interval · 指定窗口内增量）",
                snapshot = entity.latestInterval,
                emptyText = "无区间快照（缺失，不显示为 0）",
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = palette.surfaceSoft,
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "区间合计（interval_totals）",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = palette.textPrimary,
                    )
                    Text(
                        text = "仅当筛选范围内每一条区间快照都提供某指标时才求和；否则保持缺失 null，绝不部分求和或填零。",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textMuted,
                    )
                    AnalyticsContract.allowedMetrics(entity.entityType).forEach { metric ->
                        val value = entity.intervalTotals[metric]
                        Text(
                            text = "$metric = ${value?.toString() ?: "缺失（null · 非全部区间快照提供）"}",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SemanticsBlock(
    title: String,
    snapshot: AnalyticsSnapshotOut?,
    emptyText: String,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSoft,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textPrimary,
            )
            if (snapshot == null) {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
            } else {
                Text(
                    text = "来源 ${analyticsSourceLabel(snapshot.source)}（${snapshot.source}） · 采集 ${snapshot.capturedAtUtc} · 快照 #${snapshot.snapshotId}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                )
                Text(
                    text = analyticsWindowLabel(snapshot.semantics, snapshot.windowStartUtc, snapshot.windowEndUtc),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
                metricCells(snapshot.entityType, snapshot.metrics, snapshot.missingMetrics).forEach { cell ->
                    Text(
                        text = "${cell.name} = ${cell.display}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (cell.missing) palette.textMuted else palette.textPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun SnapshotHistoryCard(snapshot: AnalyticsSnapshotOut) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SemanticsBadge(snapshot.semantics)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "${analyticsEntityTypeLabel(snapshot.entityType)} · ${snapshot.entityKey}",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "#${snapshot.snapshotId}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
            }
            Text(
                text = "来源：${analyticsSourceLabel(snapshot.source)}（${snapshot.source}） · 采集时间：${snapshot.capturedAtUtc}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
            )
            Text(
                text = analyticsWindowLabel(snapshot.semantics, snapshot.windowStartUtc, snapshot.windowEndUtc),
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
            )
            Text(
                text = metricCells(snapshot.entityType, snapshot.metrics, snapshot.missingMetrics)
                    .joinToString(" · ") { "${it.name}=${it.display}" },
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textPrimary,
            )
            if (snapshot.missingMetrics.isNotEmpty()) {
                Text(
                    text = "缺失指标（missing_metrics）：${snapshot.missingMetrics.joinToString("、")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.warningContent,
                )
            }
            if (snapshot.importedAt.isNotBlank() || snapshot.contentHash.isNotBlank()) {
                Text(
                    text = "导入时间 ${snapshot.importedAt.ifBlank { "缺失" }} · 内容哈希 ${snapshot.contentHash.ifBlank { "缺失" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SemanticsBadge(semantics: String) {
    val palette = studioPalette()
    val tone = when (semantics) {
        "cumulative" -> StatusTone(palette.editFill, palette.editContent)
        "interval" -> StatusTone(palette.warningFill, palette.warningContent)
        else -> StatusTone(palette.surfaceSoft, palette.textSecondary)
    }
    Surface(shape = RoundedCornerShape(999.dp), color = tone.fill) {
        Text(
            text = analyticsSemanticsShort(semantics),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = tone.content,
        )
    }
}

@Composable
private fun ImportCard(
    rawJson: String,
    preview: ImportParseResult.Valid?,
    parseError: String?,
    importing: Boolean,
    onRawChange: (String) -> Unit,
    onCopySample: () -> Unit,
    onParse: () -> Unit,
    onClear: () -> Unit,
    onRequestConfirm: () -> Unit,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "导入脱敏聚合统计 JSON",
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            Text(
                text = "仅接受用户自有脱敏聚合快照（source = manual_import / user_export / mock_fixture）；不自动抓取、不接受身份明细、文件路径、凭据或任意 SQL。输入框默认为空，示例仅可复制。",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = palette.surfaceSoft,
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "内置合规格式示例（仅供复制，不预填）",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = palette.textPrimary,
                        )
                        TextButton(onClick = onCopySample) { Text("复制格式示例") }
                    }
                    Text(
                        text = ANALYTICS_IMPORT_SAMPLE_JSON,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = palette.textSecondary,
                        maxLines = 14,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            OutlinedTextField(
                value = rawJson,
                onValueChange = onRawChange,
                modifier = Modifier.fillMaxWidth().testTag("analytics-import-input"),
                enabled = !importing,
                minLines = 6,
                maxLines = 12,
                label = { Text("粘贴脱敏聚合 JSON（空输入不会导入）") },
                placeholder = { Text("{\"snapshots\": [...]}") },
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onParse, enabled = !importing) { Text("解析并预览") }
                TextButton(onClick = onClear, enabled = !importing) { Text("清空") }
            }
            if (parseError != null) {
                Text(
                    text = parseError,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.dangerContent,
                )
            }
            if (preview != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = palette.successFill,
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "解析通过：共 ${preview.request.snapshots.size} 条；批内重复 ${preview.duplicateCount} 条（服务端将标记 duplicate）；同标识不同值会在预览阶段被拦截或由服务端 409 整体回滚。",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.successContent,
                        )
                        preview.request.snapshots.take(8).forEachIndexed { index, snap ->
                            Text(
                                text = "${index + 1}. ${analyticsEntityTypeLabel(snap.entityType)} · ${snap.entityKey} · " +
                                    "${analyticsSemanticsShort(snap.semantics)} · 来源 ${snap.source} · 采集 ${snap.capturedAtUtc}" +
                                    if (snap.semantics == "interval") {
                                        " · 窗口 ${snap.windowStartUtc} → ${snap.windowEndUtc}"
                                    } else {
                                        ""
                                    },
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (preview.request.snapshots.size > 8) {
                            Text(
                                text = "…另有 ${preview.request.snapshots.size - 8} 条",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                            )
                        }
                        Row {
                            Spacer(Modifier.weight(1f))
                            Button(
                                onClick = onRequestConfirm,
                                enabled = !importing,
                                modifier = Modifier.testTag("analytics-import-next"),
                            ) {
                                Text("下一步：二次确认导入")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImportConfirmDialog(
    preview: ImportParseResult.Valid,
    importing: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val palette = studioPalette()
    AlertDialog(
        onDismissRequest = { if (!importing) onDismiss() },
        modifier = Modifier.testTag("analytics-import-confirm"),
        title = { Text("确认导入统计快照") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "将向当前服务器提交 ${preview.request.snapshots.size} 条脱敏聚合快照。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textPrimary,
                )
                Text(
                    text = "批内重复 ${preview.duplicateCount} 条由服务端幂等标记为 duplicate；与已有或批内同标识但值不同的快照会返回 409 冲突并整批回滚，不写入部分数据。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary,
                )
                Text(
                    text = "仅发送上述聚合 JSON，不包含身份明细、凭据、文件或自动采集内容；导入只新增/保留历史快照，不改排序、封面或发布状态。",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = !importing) {
                Text(if (importing) "导入中…" else "确认导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !importing) { Text("取消") }
        },
    )
}

@Composable
private fun SuggestionCardSection(
    state: AnalyticsState,
    suggesting: Boolean,
    onRules: () -> Unit,
    onRequestAi: () -> Unit,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "只读建议与可核查证据",
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            Text(
                text = "规则建议由确定性规则生成，不调用模型。AI 建议仅在手动点击并再次明确同意后请求；服务端只发送聚合统计值、实体键与允许的证据 ID，不含原始记录、凭据、文件或 SQL 能力。所有建议只读（read_only=true、applied=false），不改变排序、封面或发布状态；AI 不可用、失败或证据越界时明确回落规则建议。",
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onRules, enabled = !suggesting) {
                    Text(if (suggesting) "请求中…" else "规则建议（不调用 AI）")
                }
                TextButton(onClick = onRequestAi, enabled = !suggesting) { Text("请求 AI 建议…") }
            }
            val response = state.suggestion
            if (response != null) {
                SuggestionResponseBlock(response)
            }
        }
    }
}

@Composable
private fun SuggestionResponseBlock(response: AnalyticsSuggestResponse) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSoft,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = "模式：${analyticsSuggestionModeLabel(response)}",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textPrimary,
            )
            Text(
                text = "ai_requested=${response.aiRequested} · ai_used=${response.aiUsed} · " +
                    "ai_status=${response.aiStatus}（${analyticsAiStatusLabel(response.aiStatus)}） · model_used=${response.modelUsed.ifBlank { "none" }}",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
            )
            Text(
                text = "只读：read_only=${response.readOnly} · applied=${response.applied}（不会自动应用）",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary,
            )
            analyticsAiFallbackNotice(response)?.let { fallback ->
                Surface(shape = RoundedCornerShape(12.dp), color = palette.warningFill) {
                    Text(
                        text = "已回落规则建议：$fallback",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.warningContent,
                    )
                }
            }
            if (response.message.isNotBlank()) {
                Text(
                    text = "服务端说明：${response.message}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textSecondary,
                )
            }
            if (response.warnings.isNotEmpty()) {
                Text(
                    text = "警告：${response.warnings.joinToString("；")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.warningContent,
                )
            }
            if (response.allowedEvidenceIds.isNotEmpty()) {
                Text(
                    text = "允许证据 ID（${response.allowedEvidenceIds.size}）：${response.allowedEvidenceIds.joinToString("、")}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = palette.textMuted,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (response.suggestions.isEmpty()) {
                Text(
                    text = "暂无建议（无匹配来源时不生成假建议）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
            } else {
                response.suggestions.forEach { suggestion ->
                    SuggestionItem(suggestion)
                }
            }
        }
    }
}

@Composable
private fun SuggestionItem(suggestion: AnalyticsSuggestion) {
    val palette = studioPalette()
    val isAi = suggestion.origin == "ai"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (isAi) palette.editFill else palette.surface,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = analyticsSuggestionOriginLabel(suggestion.origin),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = if (isAi) palette.editContent else palette.textSecondary,
                )
                Text(
                    text = "只读=${suggestion.readOnly} · 未应用=${!suggestion.applied}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                )
            }
            Text(
                text = suggestion.title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = palette.textPrimary,
            )
            Text(
                text = suggestion.rationale,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.textSecondary,
            )
            Text(
                text = "证据 ID：${suggestion.evidenceIds.joinToString("、").ifBlank { "缺失（无证据）" }}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = palette.textMuted,
            )
        }
    }
}

@Composable
private fun AiConsentDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("analytics-ai-consent"),
        title = { Text("同意调用 AI 建议？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "仅在您点击确认后才会发送 use_ai=true 请求，不会自动请求 AI。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "只发送聚合统计数据：聚合指标值、实体键、来源与允许的证据 ID。不会发送原始明细记录、凭据、文件、Cookie 或 SQL 能力。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "AI 输出只读且需通过允许证据 ID 校验；若模型未配置、调用失败、无来源或证据越界，将明确回落为规则建议，不会泄露无效建议。",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text("同意并请求 AI 建议") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
