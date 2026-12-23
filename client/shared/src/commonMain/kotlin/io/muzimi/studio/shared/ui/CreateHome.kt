package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.media.MediaSession
import io.muzimi.studio.shared.profile.ConnectionManager
import io.muzimi.studio.shared.profile.ConnectionMode
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.SampleDrafts
import io.muzimi.studio.shared.review.key
import io.muzimi.studio.shared.review.status

@Composable
internal fun CreateHome(
    platform: StudioPlatform,
    manager: ConnectionManager,
    onOpenSettings: () -> Unit,
    onOpenReview: (String?) -> Unit,
    onOpenImport: () -> Unit,
    onOpenJob: (String) -> Unit,
    onOpenWorkbench: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenPackLibrary: () -> Unit,
    onOpenAnalytics: () -> Unit,
    refreshKey: Int = 0,
    lowBandwidth: Boolean = false,
) {
    val palette = studioPalette()
    val connection by manager.state.collectAsState()
    val server = connection.mode as? ConnectionMode.Server
    val media: MediaSession? = if (server != null) manager.activeMediaSession() else null
    val sampleDrafts = remember { SampleDrafts.initial() }
    val heroCatSeed = sampleDrafts.firstOrNull { it.summary.characterName.contains("猫") }?.previewSeed ?: 0
    val heroPenguinSeed = sampleDrafts.firstOrNull { it.summary.characterName.contains("企鹅") }?.previewSeed ?: 2

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(palette.backgroundTop, palette.backgroundBottom))),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            contentPadding = PaddingValues(start = 20.dp, top = 10.dp, end = 20.dp, bottom = 108.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "create-header") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "创作",
                            style = MaterialTheme.typography.displaySmall,
                            color = palette.textPrimary,
                        )
                        Text(
                            server?.let { "${it.profileName} · ${if (it.isRemote) "HTTPS" else "局域网/本机"}" } ?: "本地示例模式",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    RoundIconButton(
                        description = "连接与设置",
                        onClick = onOpenSettings,
                        size = 40,
                        fill = palette.surface,
                        content = palette.textPrimary,
                        modifier = Modifier.testTag("open-settings"),
                    ) {
                        SettingsIcon(palette.textPrimary, Modifier.size(17.dp))
                    }
                }
            }

            item(key = "create-hero") {
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag("create-import-hero"),
                    shape = RoundedCornerShape(26.dp),
                    color = palette.successFill,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "制作新贴纸",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = palette.textPrimary,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "选图后自动分类、编包并生成草稿，不确定项再请你确认。",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary,
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(
                                if (server == null) "连接服务器后导入" else "＋ 导入素材",
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(palette.primary)
                                    .clickable {
                                        if (server == null) onOpenSettings() else onOpenImport()
                                    }
                                    .testTag("create-import-button")
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                                style = MaterialTheme.typography.labelLarge,
                                color = palette.onPrimary,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(
                            modifier = Modifier.size(84.dp).clip(RoundedCornerShape(24.dp)).background(palette.surface),
                            contentAlignment = Alignment.Center,
                        ) {
                            MascotArt(
                                kind = MascotKind.OrangeHatCat,
                                expression = heroCatSeed % 5,
                                variant = heroCatSeed % 8,
                                modifier = Modifier
                                    .size(58.dp)
                                    .align(Alignment.TopStart)
                                    .offset(x = (-4).dp, y = (-2).dp),
                            )
                            MascotArt(
                                kind = MascotKind.Penguin,
                                expression = heroPenguinSeed % 5,
                                variant = heroPenguinSeed % 8,
                                modifier = Modifier
                                    .size(50.dp)
                                    .align(Alignment.BottomEnd)
                                    .offset(x = 2.dp, y = 4.dp),
                            )
                        }
                    }
                }
            }

            item(key = "create-workflows") {
                WorkflowOverview(
                    manager = manager,
                    refreshKey = refreshKey,
                    onOpenJob = onOpenJob,
                    onReview = { onOpenReview(it) },
                    onCreateImport = { if (server == null) onOpenSettings() else onOpenImport() },
                )
            }

            val drafts = if (server != null) {
                connection.serverDrafts
            } else {
                sampleDrafts
            }
            if (drafts.isNotEmpty()) {
                item(key = "create-queue-header") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "审核队列",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = palette.textPrimary,
                        )
                        TextButton(onClick = { onOpenReview(null) }, modifier = Modifier.testTag("create-open-queue")) {
                            Text("审核全部 ${drafts.size}", color = palette.primary)
                        }
                    }
                }
                item(key = "create-queue-list") {
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        drafts.take(4).forEach { draft ->
                            HomeDraftRow(
                                draft = draft,
                                isServer = server != null,
                                mediaSession = media,
                                lowBandwidth = lowBandwidth,
                                onClick = { onOpenReview(draft.key) },
                            )
                        }
                    }
                }
            }

            item(key = "create-tools") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "更多工具",
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.textSecondary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HomeLink("工作台", "手动分阶段", Modifier.weight(1f), onOpenWorkbench)
                        HomeLink("任务中心", "日志与取消", Modifier.weight(1f), onOpenTasks)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HomeLink("贴纸库", "编包与同步", Modifier.weight(1f), onOpenPackLibrary)
                        HomeLink("数据中心", "只读统计", Modifier.weight(1f), onOpenAnalytics)
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeDraftRow(
    draft: ReviewDraft,
    isServer: Boolean,
    mediaSession: MediaSession?,
    lowBandwidth: Boolean,
    onClick: () -> Unit,
) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("home-draft-${draft.key}"),
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isServer) {
                DraftThumbnail(
                    draft = draft,
                    palette = palette,
                    modifier = Modifier.size(52.dp),
                    gap = 2.dp,
                    corner = 12.dp,
                    isServer = true,
                    session = mediaSession,
                    lowBandwidth = lowBandwidth,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.surfaceSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    MascotArt(
                        kind = mascotKindFor(draft.summary.characterName, draft.previewSeed),
                        expression = draft.previewSeed % 5,
                        variant = draft.previewSeed % 8,
                        modifier = Modifier.size(44.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    draft.summary.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "${draft.summary.characterName} · 画师 ${draft.summary.artistName} · ${draft.summary.stickerCount} 张",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            StatusPill(draft.status)
        }
    }
}

@Composable
private fun HomeLink(title: String, detail: String, modifier: Modifier, onClick: () -> Unit) {
    val palette = studioPalette()
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge, color = palette.textPrimary)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
        }
    }
}
