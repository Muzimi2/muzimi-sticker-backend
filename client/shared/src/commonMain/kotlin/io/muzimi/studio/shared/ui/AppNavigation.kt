package io.muzimi.studio.shared.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.StudioPlatform
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** V2 top-level destinations shared by Android and Windows. */
enum class AppDestination(val label: String) {
    CREATE("创作"),
    LIBRARY("作品库"),
    IDEAS("选题"),
}

val primaryDestinations: List<AppDestination> = listOf(
    AppDestination.CREATE,
    AppDestination.LIBRARY,
    AppDestination.IDEAS,
)

@Composable
fun StudioNavigationShell(
    platform: StudioPlatform,
    destination: AppDestination,
    onSelect: (AppDestination) -> Unit,
    contentKey: Any? = destination,
    contentDepth: Int = 0,
    content: @Composable () -> Unit,
) {
    // Library and ideas screens own no system-bar padding; add the top inset once here.
    // CreateHome already consumes the full safeDrawing inset itself, so never double-pad it.
    val topSafeInset = contentDepth == 0 && destination != AppDestination.CREATE

    if (platform == StudioPlatform.Desktop) {
        Row(modifier = Modifier.fillMaxSize()) {
            DesktopSidebar(destination = destination, onSelect = onSelect)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .then(
                        if (topSafeInset) {
                            Modifier.windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top),
                            )
                        } else {
                            Modifier
                        },
                    ),
            ) {
                SpringRouteContent(
                    routeKey = contentKey,
                    depth = contentDepth,
                    modifier = Modifier.fillMaxSize(),
                ) { content() }
            }
        }
    } else {
        MobileNavigationShell(
            destination = destination,
            onSelect = onSelect,
            contentKey = contentKey,
            contentDepth = contentDepth,
            topSafeInset = topSafeInset,
            content = content,
        )
    }
}

@Composable
private fun MobileNavigationShell(
    destination: AppDestination,
    onSelect: (AppDestination) -> Unit,
    contentKey: Any?,
    contentDepth: Int,
    topSafeInset: Boolean,
    content: @Composable () -> Unit,
) {
    val reduceMotion = LocalStudioReduceMotion.current
    val density = LocalDensity.current
    val enterDistancePx = with(density) { 30.dp.toPx() }
    val dragParallax = 0.32f
    val tabs = primaryDestinations
    val targetIndex = tabs.indexOf(destination).coerceIn(0, tabs.lastIndex)
    val scope = rememberCoroutineScope()

    val indicatorAnim = remember { Animatable(targetIndex.toFloat()) }
    val contentAnim = remember { Animatable(0f) }
    var dragTabs by remember { mutableStateOf(0f) }
    var barWidthPx by remember { mutableStateOf(1f) }
    var navJob by remember { mutableStateOf<Job?>(null) }
    var skipNextContentEffect by remember { mutableStateOf(false) }
    var previousContentKey by remember { mutableStateOf(contentKey) }
    var previousDepth by remember { mutableStateOf(contentDepth) }
    var previousDestIndex by remember { mutableStateOf(targetIndex) }

    DisposableEffect(Unit) {
        onDispose { navJob?.cancel() }
    }

    LaunchedEffect(contentKey, reduceMotion) {
        val changed = previousContentKey != contentKey
        val oldDepth = previousDepth
        val oldDest = previousDestIndex
        previousContentKey = contentKey
        previousDepth = contentDepth
        previousDestIndex = targetIndex
        if (!changed) return@LaunchedEffect
        if (skipNextContentEffect) {
            skipNextContentEffect = false
            return@LaunchedEffect
        }
        navJob?.cancel()
        if (reduceMotion) {
            navJob = scope.launch {
                indicatorAnim.snapTo(targetIndex.toFloat())
                contentAnim.snapTo(0f)
            }
            return@LaunchedEffect
        }
        val direction = when {
            contentDepth > oldDepth -> 1f
            contentDepth < oldDepth -> -1f
            targetIndex > oldDest -> 1f
            targetIndex < oldDest -> -1f
            else -> 1f
        }
        navJob = scope.launch {
            if (abs(contentAnim.value) < 0.01f) {
                contentAnim.snapTo(direction * enterDistancePx)
            }
            coroutineScope {
                launch {
                    contentAnim.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            dampingRatio = 0.84f,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                    )
                }
                launch {
                    if (abs(indicatorAnim.value - targetIndex.toFloat()) > 0.001f) {
                        indicatorAnim.animateTo(
                            targetValue = targetIndex.toFloat(),
                            animationSpec = spring(
                                dampingRatio = 0.82f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        )
                    }
                }
            }
        }
    }

    val tabWidthPx = (barWidthPx / tabs.size).coerceAtLeast(1f)
    val visualIndicator = (indicatorAnim.value + dragTabs).coerceIn(0f, tabs.lastIndex.toFloat())
    val visualContentShift = contentAnim.value - dragTabs * tabWidthPx * dragParallax

    fun handleDragStart() {
        navJob?.cancel()
        dragTabs = 0f
    }

    fun handleDrag(absoluteDragTabs: Float) {
        val maxDragTabs = tabs.lastIndex.coerceAtLeast(1).toFloat()
        dragTabs = absoluteDragTabs.coerceIn(-maxDragTabs, maxDragTabs)
    }

    fun handleDragEnd(
        targetIndex: Int,
        startIndex: Int,
        displacementTabs: Float,
        velocityTabs: Float,
        gestureTabWidthPx: Float,
    ) {
        val maxDragTabs = tabs.lastIndex.coerceAtLeast(1).toFloat()
        val clampedTarget = targetIndex.coerceIn(0, tabs.lastIndex)
        val releasedTabs = displacementTabs.coerceIn(-maxDragTabs, maxDragTabs)
        val fromIndicator = (indicatorAnim.value + releasedTabs).coerceIn(0f, tabs.lastIndex.toFloat())
        val fromContent = contentAnim.value - releasedTabs * gestureTabWidthPx * dragParallax
        val contentVelocity = -velocityTabs * gestureTabWidthPx * dragParallax
        val changed = clampedTarget != startIndex
        if (changed) {
            skipNextContentEffect = true
            onSelect(tabs[clampedTarget])
        }
        navJob?.cancel()
        navJob = scope.launch {
            if (reduceMotion) {
                dragTabs = 0f
                indicatorAnim.snapTo(clampedTarget.toFloat())
                contentAnim.snapTo(0f)
                return@launch
            }
            indicatorAnim.snapTo(fromIndicator)
            if (changed) {
                val enterShift = when {
                    abs(releasedTabs) > 0.05f -> releasedTabs * gestureTabWidthPx * dragParallax
                    velocityTabs < 0f -> -enterDistancePx
                    velocityTabs > 0f -> enterDistancePx
                    else -> if (clampedTarget > startIndex) enterDistancePx else -enterDistancePx
                }
                contentAnim.snapTo(enterShift)
                dragTabs = 0f
                coroutineScope {
                    launch {
                        indicatorAnim.animateTo(
                            targetValue = clampedTarget.toFloat(),
                            animationSpec = spring(
                                dampingRatio = 0.82f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialVelocity = velocityTabs,
                        )
                    }
                    launch {
                        contentAnim.animateTo(
                            targetValue = 0f,
                            animationSpec = spring(
                                dampingRatio = 0.84f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialVelocity = contentVelocity,
                        )
                    }
                }
            } else {
                contentAnim.snapTo(fromContent)
                dragTabs = 0f
                coroutineScope {
                    launch {
                        indicatorAnim.animateTo(
                            targetValue = clampedTarget.toFloat(),
                            animationSpec = spring(
                                dampingRatio = 0.82f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialVelocity = velocityTabs,
                        )
                    }
                    launch {
                        contentAnim.animateTo(
                            targetValue = 0f,
                            animationSpec = spring(
                                dampingRatio = 0.84f,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                            initialVelocity = contentVelocity,
                        )
                    }
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .then(
                    if (topSafeInset) {
                        Modifier.windowInsetsPadding(
                            WindowInsets.safeDrawing.only(WindowInsetsSides.Top),
                        )
                    } else {
                        Modifier
                    },
                )
                .graphicsLayer {
                    translationX = visualContentShift
                    alpha = 1f - (abs(visualContentShift) / (enterDistancePx * 4f)).coerceIn(0f, 0.12f)
                },
        ) {
            key(contentKey) { content() }
        }
        MobileBottomBar(
            destination = destination,
            selectedIndex = targetIndex,
            onSelect = onSelect,
            indicatorPosition = visualIndicator,
            onWidthChanged = { width -> if (width > 1f) barWidthPx = width },
            onDragStart = { handleDragStart() },
            onDrag = { value -> handleDrag(value) },
            onDragEnd = { target, start, displacementTabs, velocityTabs, tabWidth ->
                // Pass indices explicitly: bound local-function references compare equal even
                // when their captured targetIndex differs, which can keep a stale closure.
                handleDragEnd(target, start, displacementTabs, velocityTabs, tabWidth)
            },
        )
    }
}

/**
 * Spring transition for secondary routes and desktop content. The outgoing page is disposed
 * immediately (keyed content) so old side effects/caches cannot leak, while the incoming page
 * springs into place and a new key interrupts the running spring from its current frame.
 */
@Composable
fun SpringRouteContent(
    routeKey: Any?,
    modifier: Modifier = Modifier,
    depth: Int = 0,
    reduceMotion: Boolean = LocalStudioReduceMotion.current,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val shiftPx = with(density) { 28.dp.toPx() }
    val scope = rememberCoroutineScope()
    var offset by remember { mutableStateOf(0f) }
    var velocity by remember { mutableStateOf(0f) }
    var previousKey by remember { mutableStateOf(routeKey) }
    var previousDepth by remember { mutableStateOf(depth) }
    var job by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { job?.cancel() }
    }

    LaunchedEffect(routeKey, reduceMotion) {
        val changed = previousKey != routeKey
        val oldDepth = previousDepth
        val direction = when {
            depth > oldDepth -> 1f
            depth < oldDepth -> -1f
            offset >= 0f -> 1f
            else -> -1f
        }
        previousKey = routeKey
        previousDepth = depth
        if (!changed) return@LaunchedEffect
        job?.cancel()
        if (reduceMotion) {
            offset = 0f
            velocity = 0f
            return@LaunchedEffect
        }
        val start = if (abs(offset) < 0.001f) direction.also { offset = it } else offset
        val startVelocity = velocity
        job = scope.launch {
            springToRest(start, startVelocity) { value, frameVelocity ->
                offset = value
                velocity = frameVelocity
            }
            offset = 0f
            velocity = 0f
        }
    }

    Box(
        modifier = modifier.graphicsLayer {
            translationX = offset * shiftPx
            alpha = 1f - abs(offset).coerceIn(0f, 1f) * 0.12f
        },
    ) {
        key(routeKey) { content() }
    }
}

/**
 * Overlay host (settings/import sheets): content is only composed while visible, so closing
 * disposes it immediately; opening springs it in and rapid re-toggling interrupts cleanly.
 */
@Composable
fun SpringOverlayRoute(
    visible: Boolean,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = LocalStudioReduceMotion.current,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val shiftPx = with(density) { 28.dp.toPx() }
    val scope = rememberCoroutineScope()
    var offset by remember { mutableStateOf(0f) }
    var velocity by remember { mutableStateOf(0f) }
    var wasVisible by remember { mutableStateOf(visible) }
    var job by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(Unit) {
        onDispose { job?.cancel() }
    }

    LaunchedEffect(visible, reduceMotion) {
        if (visible && !wasVisible) {
            wasVisible = true
            job?.cancel()
            if (reduceMotion) {
                offset = 0f
                velocity = 0f
                return@LaunchedEffect
            }
            val start = if (abs(offset) < 0.001f) 1f.also { offset = it } else offset
            val startVelocity = velocity
            job = scope.launch {
                springToRest(start, startVelocity) { value, frameVelocity ->
                    offset = value
                    velocity = frameVelocity
                }
                offset = 0f
                velocity = 0f
            }
        } else if (!visible) {
            wasVisible = false
            job?.cancel()
            offset = 0f
            velocity = 0f
        }
    }

    if (visible) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = offset * shiftPx
                    alpha = 1f - abs(offset).coerceIn(0f, 1f) * 0.12f
                },
        ) {
            content()
        }
    }
}

private suspend fun springToRest(
    initialOffset: Float,
    initialVelocity: Float,
    onFrame: (offset: Float, velocity: Float) -> Unit,
) {
    val mark = TimeSource.Monotonic.markNow()
    var lastTime = 0L
    var lastValue = initialOffset
    var velocity = initialVelocity
    animate(
        initialValue = initialOffset,
        targetValue = 0f,
        initialVelocity = initialVelocity,
        animationSpec = spring(
            dampingRatio = 0.84f,
            stiffness = Spring.StiffnessMediumLow,
        ),
    ) { value, _ ->
        val now = mark.elapsedNow().inWholeMilliseconds
        if (now > lastTime) {
            velocity = (value - lastValue) / ((now - lastTime) / 1000f)
            lastTime = now
            lastValue = value
        }
        onFrame(value, velocity)
    }
}

@Composable
private fun DesktopSidebar(
    destination: AppDestination,
    onSelect: (AppDestination) -> Unit,
) {
    val palette = studioPalette()
    Surface(
        color = palette.surface,
        modifier = Modifier
            .fillMaxHeight()
            .width(92.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 12.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StickerGlyph(
                palette = palette,
                modifier = Modifier.size(36.dp),
                description = "Muzimi2 Studio 标志",
            )
            Spacer(Modifier.height(18.dp))
            primaryDestinations.forEach { item ->
                SidebarItem(
                    destination = item,
                    selected = item == destination,
                    onClick = { onSelect(item) },
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun SidebarItem(
    destination: AppDestination,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = studioPalette()
    val contentColor = if (selected) palette.primary else palette.textSecondary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) palette.surfaceSoft else Color.Transparent)
            .clickable(role = Role.Tab, onClick = onClick)
            .testTag("nav-${destination.name.lowercase()}")
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NavigationIcon(destination = destination, color = contentColor, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(5.dp))
        Text(
            text = destination.label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun MobileBottomBar(
    destination: AppDestination,
    selectedIndex: Int,
    onSelect: (AppDestination) -> Unit,
    indicatorPosition: Float,
    onWidthChanged: (Float) -> Unit,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: (
        targetIndex: Int,
        startIndex: Int,
        displacementTabs: Float,
        velocityTabs: Float,
        tabWidthPx: Float,
    ) -> Unit,
) {
    val palette = studioPalette()
    val reduceMotion = LocalStudioReduceMotion.current
    val glass = LocalStudioGlassEnabled.current && !reduceMotion
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnDrag by rememberUpdatedState(onDrag)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)
    val latestOnWidthChanged by rememberUpdatedState(onWidthChanged)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestSelectedIndex by rememberUpdatedState(selectedIndex)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 10.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .testTag("mobile-bottom-bar")
                .onSizeChanged { latestOnWidthChanged(it.width.toFloat()) }
                .pointerInput(destination, selectedIndex) {
                    awaitEachGesture {
                        val tabWidth = (size.width.toFloat() / primaryDestinations.size).coerceAtLeast(1f)
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val gestureStartIndex = latestSelectedIndex
                            .coerceIn(0, primaryDestinations.lastIndex)
                        fun finishDrag(finalTabs: Float, velocityTabs: Float) {
                            val lastIndex = primaryDestinations.lastIndex
                            val displacementTarget = (gestureStartIndex + finalTabs.roundToInt())
                                .coerceIn(0, lastIndex)
                            // A fling moves at most one adjacent tab from the gesture-start slot.
                            val velocityTarget = when {
                                velocityTabs >= 0.5f -> (gestureStartIndex + 1).coerceAtMost(lastIndex)
                                velocityTabs <= -0.5f -> (gestureStartIndex - 1).coerceAtLeast(0)
                                else -> gestureStartIndex
                            }
                            val target = if (displacementTarget != gestureStartIndex) {
                                displacementTarget
                            } else {
                                velocityTarget
                            }
                            latestOnDragEnd(
                                target,
                                gestureStartIndex,
                                finalTabs,
                                velocityTabs,
                                tabWidth,
                            )
                        }
                        var dragging = false
                        var lastX = down.position.x
                        var lastTime = down.uptimeMillis
                        var velocityPx = 0f
                        var completed = false
                        while (!completed) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                if (dragging) {
                                    val finalTabs = (lastX - down.position.x) / tabWidth
                                    finishDrag(finalTabs, velocityPx / tabWidth)
                                }
                                completed = true
                            } else if (!change.pressed) {
                                if (dragging) {
                                    val finalTabs = (change.position.x - down.position.x) / tabWidth
                                    val dt = change.uptimeMillis - lastTime
                                    if (dt > 0L) velocityPx = (change.position.x - lastX) / (dt / 1000f)
                                    latestOnDrag(finalTabs)
                                    finishDrag(finalTabs, velocityPx / tabWidth)
                                } else {
                                    val stayedTap =
                                        abs(change.position.x - down.position.x) <= viewConfiguration.touchSlop &&
                                            abs(change.position.y - down.position.y) <= viewConfiguration.touchSlop
                                    if (stayedTap) {
                                        val index = (down.position.x / tabWidth)
                                            .toInt()
                                            .coerceIn(0, primaryDestinations.lastIndex)
                                        latestOnSelect(primaryDestinations[index])
                                    }
                                }
                                completed = true
                            } else {
                                val totalDx = change.position.x - down.position.x
                                val totalDy = change.position.y - down.position.y
                                if (!dragging && abs(totalDx) > viewConfiguration.touchSlop && abs(totalDx) > abs(totalDy)) {
                                    dragging = true
                                    latestOnDragStart()
                                }
                                if (dragging) {
                                    val dt = change.uptimeMillis - lastTime
                                    if (dt > 0L) velocityPx = (change.position.x - lastX) / (dt / 1000f)
                                    lastX = change.position.x
                                    lastTime = change.uptimeMillis
                                    latestOnDrag(totalDx / tabWidth)
                                    change.consume()
                                } else {
                                    lastTime = change.uptimeMillis
                                }
                            }
                        }
                    }
                },
            shape = RoundedCornerShape(28.dp),
            color = if (glass) palette.surface.copy(alpha = 0.82f) else palette.surface,
            border = BorderStroke(1.dp, palette.outline.copy(alpha = 0.7f)),
            shadowElevation = 10.dp,
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val count = primaryDestinations.size
                val indicatorWidth = 60.dp
                val indicatorHeight = 42.dp
                val center = maxWidth * ((indicatorPosition.coerceIn(0f, (count - 1).toFloat()) + 0.5f) / count)
                Box(
                    modifier = Modifier
                        .offset(x = center - indicatorWidth / 2, y = 9.dp)
                        .width(indicatorWidth)
                        .height(indicatorHeight)
                        .clip(RoundedCornerShape(18.dp))
                        .background(palette.primary.copy(alpha = 0.14f)),
                )
                Row(modifier = Modifier.fillMaxSize()) {
                    primaryDestinations.forEach { item ->
                        val selected = item == destination
                        val contentColor = if (selected) palette.primary else palette.textSecondary
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .semantics {
                                    this.role = Role.Tab
                                    this.selected = selected
                                    onClick(label = item.label) {
                                        onSelect(item)
                                        true
                                    }
                                }
                                .testTag("nav-${item.name.lowercase()}"),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            NavigationIcon(destination = item, color = contentColor, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavigationIcon(
    destination: AppDestination,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.095f
        when (destination) {
            AppDestination.CREATE -> {
                // Four-point sparkle: creation / new sticker.
                drawLine(color, Offset(w * 0.50f, h * 0.16f), Offset(w * 0.50f, h * 0.84f), sw, StrokeCap.Round)
                drawLine(color, Offset(w * 0.16f, h * 0.50f), Offset(w * 0.84f, h * 0.50f), sw, StrokeCap.Round)
                drawLine(color, Offset(w * 0.27f, h * 0.27f), Offset(w * 0.73f, h * 0.73f), sw * 0.75f, StrokeCap.Round)
                drawLine(color, Offset(w * 0.73f, h * 0.27f), Offset(w * 0.27f, h * 0.73f), sw * 0.75f, StrokeCap.Round)
            }
            AppDestination.LIBRARY -> {
                // 2x2 grid of works.
                val r = sw * 0.5f
                listOf(0.34f to 0.34f, 0.66f to 0.34f, 0.34f to 0.66f, 0.66f to 0.66f).forEach { (x, y) ->
                    drawLine(color, Offset(w * x, h * y), Offset(w * x + 0.01f, h * y), sw * 2.2f, StrokeCap.Round)
                    drawCircle(color, r, Offset(w * x, h * y))
                }
            }
            AppDestination.IDEAS -> {
                // Light bulb / idea.
                drawCircle(color, sw * 2.6f, Offset(w * 0.50f, h * 0.40f), style = androidx.compose.ui.graphics.drawscope.Stroke(width = sw))
                drawLine(color, Offset(w * 0.41f, h * 0.66f), Offset(w * 0.59f, h * 0.66f), sw, StrokeCap.Round)
                drawLine(color, Offset(w * 0.43f, h * 0.78f), Offset(w * 0.57f, h * 0.78f), sw, StrokeCap.Round)
            }
        }
    }
}
