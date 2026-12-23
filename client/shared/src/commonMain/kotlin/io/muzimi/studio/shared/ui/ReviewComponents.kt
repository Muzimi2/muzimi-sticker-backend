package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.muzimi.studio.shared.contract.DraftStatus
import io.muzimi.studio.shared.review.ReviewDraft
import io.muzimi.studio.shared.review.ReviewFilter

data class StatusTone(val fill: Color, val content: Color)

fun statusTone(status: DraftStatus, palette: StudioPalette): StatusTone = when (status) {
    DraftStatus.DRAFT -> StatusTone(palette.surfaceSoft, palette.textSecondary)
    DraftStatus.PENDING_REVIEW -> StatusTone(palette.editFill, palette.editContent)
    DraftStatus.REJECTED -> StatusTone(palette.returnFill, palette.returnContent)
    DraftStatus.REVISING -> StatusTone(palette.warningFill, palette.warningContent)
    DraftStatus.PUBLISHED -> StatusTone(palette.successFill, palette.successContent)
    DraftStatus.FAILED -> StatusTone(palette.dangerFill, palette.dangerContent)
}

val ReviewDraft.hasExpiryWarning: Boolean
    get() = isExpired || summary.isStale

val ReviewDraft.expiryLabel: String
    get() = when {
        isExpired -> "预览已过期"
        summary.isStale -> "预览待重建"
        else -> ""
    }

@Composable
fun StatusPill(
    status: DraftStatus,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    val tone = statusTone(status, palette)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(tone.fill)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tone.content),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = status.label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = tone.content,
        )
    }
}

@Composable
fun ExpiryPill(
    draft: ReviewDraft,
    modifier: Modifier = Modifier,
) {
    if (!draft.hasExpiryWarning) return
    val palette = studioPalette()
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.warningFill)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ClockIcon(palette.warningContent, Modifier.size(11.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            text = draft.expiryLabel,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = palette.warningContent,
        )
    }
}

@Composable
fun SampleBadge(modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.surfaceSoft)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SparkleIcon(palette.primary, Modifier.size(11.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            text = "示例",
            style = MaterialTheme.typography.labelSmall,
            color = palette.textSecondary,
        )
    }
}

@Composable
fun ServerBadge(
    label: String = "服务器",
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.successFill)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(palette.successContent),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = palette.successContent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun FilterPills(
    drafts: List<ReviewDraft>,
    selected: ReviewFilter,
    onSelected: (ReviewFilter) -> Unit,
    modifier: Modifier = Modifier,
    wrapped: Boolean = false,
) {
    if (wrapped) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            ReviewFilter.entries.chunked(2).forEach { rowFilters ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    rowFilters.forEach { filter ->
                        FilterPillItem(
                            filter = filter,
                            count = drafts.count(filter.matches),
                            active = filter == selected,
                            onClick = { onSelected(filter) },
                        )
                    }
                }
            }
        }
    } else {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ReviewFilter.entries.forEach { filter ->
                FilterPillItem(
                    filter = filter,
                    count = drafts.count(filter.matches),
                    active = filter == selected,
                    onClick = { onSelected(filter) },
                )
            }
        }
    }
}

@Composable
private fun FilterPillItem(
    filter: ReviewFilter,
    count: Int,
    active: Boolean,
    onClick: () -> Unit,
) {
    val palette = studioPalette()
    Box(
        modifier = Modifier
            .testTag("filter-${filter.key}")
            .clip(RoundedCornerShape(999.dp))
            .background(if (active) palette.primary else palette.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = if (active) "${filter.label} $count，已选中" else "${filter.label} $count"
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "${filter.label} $count",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (active) palette.onPrimary else palette.textSecondary,
            maxLines = 1,
        )
    }
}

@Composable
fun RoundIconButton(
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fill: Color? = null,
    content: Color? = null,
    size: Int = 40,
    contentBlock: @Composable () -> Unit,
) {
    val palette = studioPalette()
    val bg = fill ?: palette.surfaceSoft
    val fg = content ?: palette.textPrimary
    Box(
        modifier = modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(if (enabled) bg else palette.surfaceSoft.copy(alpha = 0.55f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Box(modifier = Modifier.size((size * 0.46f).dp), contentAlignment = Alignment.Center) {
            if (enabled) contentBlock() else Box(Modifier.size(1.dp))
        }
        if (!enabled) {
            Box(
                modifier = Modifier
                    .size((size * 0.4f).dp)
                    .clip(CircleShape)
                    .background(palette.textMuted.copy(alpha = 0.35f)),
            )
        }
    }
}

@Composable
fun ReviewButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color = studioPalette().primary,
    content: Color = studioPalette().onPrimary,
    enabled: Boolean = true,
    contentBlock: @Composable () -> Unit,
) {
    val palette = studioPalette()
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (enabled) fill else palette.surfaceSoft)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (enabled) {
            contentBlock()
            Spacer(Modifier.width(7.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) content else palette.textMuted,
            maxLines = 1,
        )
    }
}

@Composable
fun LocalOnlyNote(
    modifier: Modifier = Modifier,
    isServer: Boolean = false,
) {
    val palette = studioPalette()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surfaceSoft.copy(alpha = 0.7f))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(palette.primary),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (isServer) {
                "服务器草稿 · 编辑/退回/提交写入已连接后端 · 发布需预检与二次确认"
            } else {
                "本地示例数据 · 不连接后端 · 编辑与退回仅更新界面"
            },
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.2.sp),
            color = palette.textMuted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MetaLine(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            modifier = Modifier.width(68.dp),
            style = MaterialTheme.typography.labelMedium,
            color = palette.textMuted,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = palette.textPrimary,
        )
    }
}

@Composable
fun SoftDivider(modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(palette.outline.copy(alpha = 0.7f)),
    )
}
