package io.muzimi.studio.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpMethod
import io.muzimi.studio.shared.net.ApiResult
import io.muzimi.studio.shared.net.MuzimiApiClient
import io.muzimi.studio.shared.net.userMessage
import io.muzimi.studio.shared.profile.ConnectionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val PUBLICATIONS_PAGE_SIZE = 30

private data class PublicationCard(
    val id: String,
    val draftKey: String,
    val title: String,
    val artist: String,
    val character: String,
    val channel: String,
    val mediaType: String,
    val html: String,
    val stickerCount: Int,
    val packNames: List<String>,
    val packUrls: List<String>,
    val messageIds: List<Long>,
    val publishedAt: String,
    val legacy: Boolean,
    val mediaUrl: String?,
    val mediaUrls: List<String>,
    val status: String,
)

private data class PublicationPage(
    val items: List<PublicationCard>,
    val total: Int,
    val offset: Int,
)

private fun JsonObject.stringField(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
private fun JsonObject.intField(key: String): Int = stringField(key).toIntOrNull() ?: 0
private fun JsonObject.longList(key: String): List<Long> = this[key]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.toLongOrNull() }.orEmpty()
private fun JsonObject.stringList(key: String): List<String> = this[key]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()

private fun JsonObject.toPublicationCard() = PublicationCard(
    id = stringField("publication_id"),
    draftKey = stringField("draft_key"),
    title = stringField("title"),
    artist = stringField("artist_name"),
    character = stringField("character_name"),
    channel = stringField("channel_id"),
    mediaType = stringField("media_type"),
    html = stringField("telegram_html"),
    stickerCount = intField("sticker_count"),
    packNames = stringList("pack_names"),
    packUrls = stringList("pack_urls"),
    messageIds = longList("message_ids"),
    publishedAt = stringField("published_at"),
    legacy = stringField("legacy").toBoolean(),
    mediaUrl = this["media_url"]?.jsonPrimitive?.contentOrNull,
    mediaUrls = stringList("media_urls"),
    status = stringField("status").ifBlank { "published" },
)

private data class CollectionRequestKey(val profileId: String?, val query: String, val filter: String)

/** Publication snapshots tagged animated/video must never be handed to the image decoder. */
internal fun publicationMediaIsAnimated(mediaType: String): Boolean =
    mediaType.trim().lowercase() in setOf("animated", "video", "mp4", "webm")

@Composable
internal fun CollectionHub(
    manager: ConnectionManager,
    onReview: (String?) -> Unit,
    onPacks: () -> Unit,
    onAnalytics: () -> Unit,
    onIdea: (String) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    val palette = studioPalette()
    val scope = rememberCoroutineScope()
    val profileId = manager.state.collectAsState().value.mode.let { it as? io.muzimi.studio.shared.profile.ConnectionMode.Server }?.profileId
    var search by rememberSaveable(profileId) { mutableStateOf("") }
    var filter by rememberSaveable(profileId) { mutableStateOf("published") }
    var page by remember(profileId) { mutableStateOf<PublicationPage?>(null) }
    var loading by remember(profileId) { mutableStateOf(false) }
    var error by remember(profileId) { mutableStateOf<String?>(null) }
    var requestKey by remember(profileId) { mutableStateOf<CollectionRequestKey?>(null) }
    var selectedPublication by remember(profileId) { mutableStateOf<PublicationCard?>(null) }
    val mediaSession = if (profileId != null) manager.activeMediaSession() else null

    val currentKey = CollectionRequestKey(profileId, search.trim(), filter)
    LaunchedEffect(currentKey, manager) {
        if (profileId == null) {
            page = null
            error = "请先连接服务器以查看作品库"
            loading = false
            return@LaunchedEffect
        }
        requestKey = currentKey
        loading = true
        error = null
        try {
            val client = manager.activeStudioClient()
            if (client == null) {
                error = "当前连接不可用，请重新连接"
                page = null
            } else {
                val query = buildMap<String, String?> {
                    put("q", currentKey.query.ifBlank { null })
                    if (currentKey.filter != "all") put("status", currentKey.filter)
                    put("limit", PUBLICATIONS_PAGE_SIZE.toString())
                    put("offset", "0")
                }
                when (val result = client.studioRequest("/api/v1/publications", query = query)) {
                    is ApiResult.Failure -> {
                        if (requestKey == currentKey) error = result.error.userMessage()
                    }
                    is ApiResult.Success -> {
                        if (requestKey == currentKey && manager.activeStudioClient() === client) {
                            val root = result.value
                            page = PublicationPage(
                                items = root["items"]?.jsonArray?.map { it.jsonObject.toPublicationCard() }.orEmpty(),
                                total = root["total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                                offset = root["offset"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (requestKey == currentKey) error = "加载作品库失败，请重试"
        } finally {
            if (requestKey == currentKey) loading = false
        }
    }

    Column(
        Modifier.fillMaxSize().fillMaxWidth(),
        verticalArrangement = Arrangement.Top,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("作品库", style = MaterialTheme.typography.headlineSmall, color = palette.textPrimary)
                Text("已发布内容 · ${page?.total ?: 0} 条", style = MaterialTheme.typography.labelMedium, color = palette.textMuted)
            }
            HubAction("选题", onClick = { onIdea("") })
            Spacer(Modifier.width(6.dp))
            HubAction("贴纸包", onClick = onPacks)
            Spacer(Modifier.width(6.dp))
            HubAction("数据", onClick = onAnalytics)
            Spacer(Modifier.width(6.dp))
            HubAction("设置", onClick = onOpenSettings)
        }
        SearchField(
            value = search,
            onValueChange = { search = it },
            placeholder = "搜索标题、画师或角色",
            modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 4.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)
                .clip(CircleShape).background(palette.surfaceSoft).padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            listOf("published" to "已发布", "uncertain" to "待核对", "all" to "全部").forEach { (value, label) ->
                val selected = filter == value
                Box(
                    Modifier.weight(1f).clip(CircleShape)
                        .background(if (selected) palette.surface else palette.surfaceSoft)
                        .clickable { filter = value }.padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = if (selected) palette.textPrimary else palette.textMuted)
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                loading && page == null -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = palette.primary)
                error != null -> EmptyPanel(
                    title = error.orEmpty(), detail = if (profileId == null) "连接服务器后才能读取隔离的发布档案" else "检查连接后下拉或切换筛选重试",
                    action = if (profileId == null) "草稿审核" else "重试",
                    onAction = { if (profileId == null) onReview(null) else { page = null; requestKey = null } },
                )
                page?.items.isNullOrEmpty() -> EmptyPanel(
                    title = "还没有匹配的发布记录",
                    detail = "正式发布、历史归档与待核对记录会在这里按当前连接分别展示。",
                    action = "返回草稿审核",
                    onAction = { onReview(null) },
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 22.dp, top = 8.dp, end = 22.dp, bottom = 110.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val entries = page?.items.orEmpty()
                    val groups = entries.groupBy { it.publishedAt.substringBefore('T').ifBlank { "历史归档" } }
                    groups.forEach { (date, itemsForDate) ->
                        item(key = "date:$date") {
                            Text(date, Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp), style = MaterialTheme.typography.labelLarge, color = palette.textSecondary)
                        }
                        items(itemsForDate, key = { "publication:${it.id}" }) { publication ->
                            PublicationRow(
                                publication = publication,
                                onReview = { selectedPublication = publication },
                                onIdea = { onIdea(publication.id) },
                            )
                        }
                    }
                    if ((page?.offset ?: 0) + entries.size < (page?.total ?: 0)) {
                        item(key = "more-publications") {
                            HubAction("加载更多（${entries.size}/${page?.total ?: 0}）", onClick = {
                                val expected = currentKey
                                val expectedPage = page ?: return@HubAction
                                if (loading) return@HubAction
                                scope.launch {
                                    loading = true
                                    try {
                                        val client = manager.activeStudioClient() ?: return@launch
                                        val nextOffset = expectedPage.offset + expectedPage.items.size
                                        val query = buildMap<String, String?> {
                                            put("q", expected.query.ifBlank { null }); put("limit", PUBLICATIONS_PAGE_SIZE.toString()); put("offset", nextOffset.toString())
                                        }
                                        val result = client.studioRequest("/api/v1/publications", query = query)
                                        if (result is ApiResult.Success && requestKey == expected && manager.activeStudioClient() === client) {
                                            val next = result.value
                                            val newItems = next["items"]?.jsonArray?.map { it.jsonObject.toPublicationCard() }.orEmpty()
                                            page = expectedPage.copy(items = expectedPage.items + newItems, total = next["total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: expectedPage.total, offset = next["offset"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: expectedPage.offset)
                                        } else if (result is ApiResult.Failure) error = result.error.userMessage()
                                    } catch (e: CancellationException) { throw e } catch (_: Exception) { error = "加载更多失败，请重试" } finally { loading = false }
                                }
                            })
                        }
                    }
                }
            }
            if (loading && page != null) CircularProgressIndicator(Modifier.align(Alignment.TopEnd).padding(12.dp).size(20.dp), strokeWidth = 2.dp, color = palette.primary)
        }
    }

    selectedPublication?.let { publication ->
        PublicationDetailSheet(
            publication = publication,
            mediaSession = mediaSession,
            onDismiss = { selectedPublication = null },
            onReview = { onReview(publication.draftKey.takeIf(String::isNotBlank)) },
            onIdea = { onIdea(publication.id) },
        )
    }
}

@Composable
private fun PublicationDetailSheet(
    publication: PublicationCard,
    mediaSession: io.muzimi.studio.shared.media.MediaSession?,
    onDismiss: () -> Unit,
    onReview: () -> Unit,
    onIdea: () -> Unit,
) {
    val palette = studioPalette()
    StudioSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SheetHeader(
                title = publication.title.ifBlank { publication.character.ifBlank { "发布记录" } },
                subtitle = "${publication.artist.ifBlank { "未知画师" }} · ${publication.character.ifBlank { "未知角色" }} · ${publication.publishedAt}",
                onClose = onDismiss,
            )
            if (publication.legacy) {
                Text("仅有发布记录：旧账本无法还原当时的媒体与完整文案。", style = MaterialTheme.typography.labelMedium, color = palette.warningContent)
            }
            val mediaUrls = (listOfNotNull(publication.mediaUrl) + publication.mediaUrls).distinct()
            when {
                mediaUrls.isEmpty() -> Unit
                publicationMediaIsAnimated(publication.mediaType) -> {
                    ArchivedPublicationVideo(
                        session = mediaSession,
                        rawUrl = mediaUrls.first(),
                        mediaType = publication.mediaType,
                    )
                    if (mediaUrls.size > 1) {
                        Text(
                            text = "该发布归档含 ${mediaUrls.size} 段动态视频，后续片段可在服务器归档中查看。",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textMuted,
                        )
                    }
                }
                publication.mediaType.equals("text", ignoreCase = true) -> Unit
                else -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        mediaUrls.take(3).forEach { url ->
                            RemoteMediaImage(
                                session = mediaSession,
                                rawUrl = url,
                                modifier = Modifier.size(94.dp),
                                contentDescription = "发布记录媒体",
                            )
                        }
                    }
                }
            }
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = palette.surfaceSoft) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("发布时的文案", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    if (publication.html.isNotBlank()) {
                        Text(renderTelegramHtml(publication.html, palette), style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                    } else {
                        Text("该记录没有保存文案快照。", style = MaterialTheme.typography.labelMedium, color = palette.textMuted)
                    }
                }
            }
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = palette.surface) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("贴纸包与贴纸", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                    Text("${publication.stickerCount} 张贴纸" + if (publication.packNames.isNotEmpty()) " · ${publication.packNames.joinToString("、")}" else "", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                    publication.packUrls.forEach { url ->
                        Text(url, style = MaterialTheme.typography.labelSmall, color = palette.successContent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    publication.messageIds.firstOrNull()?.let { messageId ->
                        Text(
                            "消息链接：https://t.me/${publication.channel.trimStart('@')}/$messageId",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textSecondary,
                        )
                    }
                    if (publication.status == "uncertain") {
                        Text("状态：待核对（发布结果未确认，请到频道核实后再处理）", style = MaterialTheme.typography.labelSmall, color = palette.warningContent)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                HubAction("整理选题 / 记录反馈", onClick = { onDismiss(); onIdea() })
                if (publication.draftKey.isNotBlank()) {
                    HubAction("打开当前草稿", onClick = { onDismiss(); onReview() })
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun PublicationRow(publication: PublicationCard, onReview: () -> Unit, onIdea: () -> Unit) {
    val palette = studioPalette()
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onReview),
        shape = RoundedCornerShape(19.dp),
        color = palette.surface,
        shadowElevation = 2.dp,
    ) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(58.dp).clip(RoundedCornerShape(17.dp)).background(palette.successFill),
                contentAlignment = Alignment.Center,
            ) {
                Text(publication.character.firstOrNull()?.toString() ?: "贴", style = MaterialTheme.typography.headlineSmall, color = palette.successContent)
            }
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(publication.title.ifBlank { publication.character.ifBlank { "无标题发布" } }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = palette.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (publication.status == "uncertain") StatusPill("待核对", palette.warningFill, palette.warningContent)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    listOf(publication.artist, publication.character, if (publication.stickerCount > 0) "${publication.stickerCount} 张" else "").filter(String::isNotBlank).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = palette.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(5.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    val detail = publication.packNames.take(2).joinToString(" · ").ifBlank { publication.publishedAt.substringAfter('T').take(5) }
                    Text(detail.ifBlank { "作品档案${if (publication.legacy) " · 历史归档" else ""}" }, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = palette.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("整理选题", Modifier.clickable(onClick = onIdea).padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, color = palette.successContent)
                }
            }
        }
    }
}

@Composable
internal fun SearchField(value: String, onValueChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    val palette = studioPalette()
    Row(modifier.clip(CircleShape).background(palette.surface).padding(horizontal = 17.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("⌕", style = MaterialTheme.typography.titleMedium, color = palette.textSecondary)
        Spacer(Modifier.width(9.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = palette.textMuted)
            BasicTextField(value, onValueChange, Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.textPrimary), singleLine = true)
        }
    }
}

@Composable
private fun HubAction(label: String, onClick: () -> Unit) {
    val palette = studioPalette()
    Text(
        label,
        Modifier.clip(CircleShape).background(palette.surface).clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelSmall,
        color = palette.successContent,
        maxLines = 1,
    )
}

@Composable
private fun EmptyPanel(title: String, detail: String, action: String, onAction: () -> Unit) {
    val palette = studioPalette()
    Column(Modifier.fillMaxSize().padding(horizontal = 36.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
        Spacer(Modifier.height(8.dp))
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = palette.textMuted)
        Spacer(Modifier.height(16.dp))
        HubAction(action, onAction)
    }
}

@Composable
private fun StatusPill(text: String, fill: androidx.compose.ui.graphics.Color, color: androidx.compose.ui.graphics.Color) {
    Text(text, Modifier.clip(CircleShape).background(fill).padding(horizontal = 9.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = color)
}
