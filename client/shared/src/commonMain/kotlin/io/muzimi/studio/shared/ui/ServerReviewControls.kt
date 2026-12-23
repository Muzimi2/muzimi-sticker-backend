package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.review.DraftFilter
import io.muzimi.studio.shared.review.QueueStatusFilter

@Composable
fun ServerFilterBar(
    filter: DraftFilter,
    onChange: (DraftFilter) -> Unit,
    loading: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    var artistInput by remember(filter.artist) { mutableStateOf(filter.artist) }
    var characterInput by remember(filter.character) { mutableStateOf(filter.character) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QueueStatusFilter.entries.forEach { status ->
                val active = filter.status == status
                Text(
                    text = status.label,
                    modifier = Modifier
                        .testTag("server-status-${status.wire ?: "all"}")
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (active) palette.primary else palette.surfaceSoft)
                        .clickable(enabled = !loading, role = Role.Button) {
                            onChange(filter.copy(status = status))
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (active) palette.onPrimary else palette.textSecondary,
                    maxLines = 1,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = artistInput,
                onValueChange = { artistInput = it },
                modifier = Modifier
                    .weight(1f)
                    .testTag("server-filter-artist"),
                label = { Text("艺术家", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
            )
            OutlinedTextField(
                value = characterInput,
                onValueChange = { characterInput = it },
                modifier = Modifier
                    .weight(1f)
                    .testTag("server-filter-character"),
                label = { Text("角色", style = MaterialTheme.typography.labelSmall) },
                singleLine = true,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "仅过期/待重建",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.textSecondary,
                )
                Switch(
                    checked = filter.expiredOnly,
                    onCheckedChange = { checked ->
                        if (!loading) onChange(filter.copy(expiredOnly = checked))
                    },
                    modifier = Modifier.testTag("server-filter-expired"),
                )
            }
            ReviewButton(
                text = "应用筛选",
                onClick = {
                    if (!loading) {
                        onChange(
                            filter.copy(
                                artist = artistInput.trim(),
                                character = characterInput.trim(),
                            ),
                        )
                    }
                },
                enabled = !loading,
                modifier = Modifier.testTag("server-filter-apply"),
                fill = palette.primary,
                content = palette.onPrimary,
            ) {}
        }
    }
}

@Composable
fun ServerPaginationBar(
    pageLabel: String,
    canPrev: Boolean,
    canNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    loading: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = studioPalette()
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ReviewButton(
            text = "上一页",
            onClick = onPrev,
            enabled = canPrev && !loading,
            modifier = Modifier.weight(1f).testTag("server-page-prev"),
            fill = palette.surfaceSoft,
            content = palette.textPrimary,
        ) {}
        Text(
            text = if (loading) "加载中…" else pageLabel,
            style = MaterialTheme.typography.labelSmall,
            color = palette.textMuted,
            maxLines = 1,
        )
        ReviewButton(
            text = "下一页",
            onClick = onNext,
            enabled = canNext && !loading,
            modifier = Modifier.weight(1f).testTag("server-page-next"),
            fill = palette.surfaceSoft,
            content = palette.textPrimary,
        ) {}
    }
}
