package io.muzimi.studio.shared.gesture

import kotlin.math.abs
import kotlin.math.exp

enum class GestureAxis { Horizontal, Vertical }

enum class QuickAction { Edit, Return }

sealed interface ReviewRelease {
    data class Rebound(val fromFraction: Float, val velocity: Float = 0f) : ReviewRelease
    data class Reveal(val action: QuickAction, val fromFraction: Float, val velocity: Float = 0f) : ReviewRelease
    data object Ignored : ReviewRelease
}

/** One of the three persistent bottomsheet heights (fraction of available height). */
enum class DrawerDetent(val fraction: Float) {
    PEEK(0.52f),
    HALF(0.74f),
    FULL(0.92f),
}

data class DrawerRelease(
    val detent: DrawerDetent,
    val fromFraction: Float,
    val velocity: Float = 0f,
)

data class DrawerState(
    val fraction: Float = DrawerDetent.FULL.fraction,
    val dragging: Boolean = false,
    val velocity: Float = 0f,
    val settledDetent: DrawerDetent = DrawerDetent.FULL,
)

/** Direct scroll-to-title mapping: no fixed-duration curve is used to fake collapsing headers. */
fun collapseFraction(scrollOffsetPx: Float, collapseRangePx: Float): Float {
    if (collapseRangePx <= 0f) return if (scrollOffsetPx > 0f) 1f else 0f
    return (scrollOffsetPx / collapseRangePx).coerceIn(0f, 1f)
}

data class ReviewGestureConfig(
    val touchSlopFraction: Float = 0.025f,
    val revealFraction: Float = 0.24f,
    val settledFraction: Float = 0.34f,
    val maxFraction: Float = 0.42f,
    val underThresholdGain: Float = 0.92f,
    val overThresholdGain: Float = 0.24f,
    val maxTiltDegrees: Float = 8f,
    val neighborFollowRatio: Float = 0.18f,
    val hapticReleaseBand: Float = 0.06f,
    val flingVelocityFractionPerSecond: Float = 1.1f,
    val maxVelocityFractionPerSecond: Float = 12f,
) {
    val hapticReleaseFraction: Float
        get() = (revealFraction - hapticReleaseBand).coerceAtLeast(0f)

    /**
     * Damped offset. Below the reveal threshold the card follows the finger almost 1:1;
     * past the threshold the remaining range is consumed with an exponentially decaying
     * slope, so pulling further gives progressively more resistance instead of a linear
     * slope followed by a hard clamp.
     */
    fun damp(rawFraction: Float): Float {
        val sign = if (rawFraction < 0f) -1f else 1f
        val magnitude = abs(rawFraction)
        val base = revealFraction * underThresholdGain
        val remaining = (maxFraction - base).coerceAtLeast(0f)
        val damped = if (magnitude <= revealFraction || remaining == 0f) {
            magnitude * underThresholdGain
        } else {
            val over = magnitude - revealFraction
            val exponent = over * overThresholdGain / remaining
            base + remaining * (1f - exp(-exponent.toDouble()).toFloat())
        }
        return sign * damped.coerceIn(0f, maxFraction)
    }

    fun tilt(offsetFraction: Float): Float {
        val normalized = (offsetFraction / settledFraction).coerceIn(-1f, 1f)
        return normalized * maxTiltDegrees
    }

    fun neighborProgress(offsetFraction: Float): Float =
        (abs(offsetFraction) / settledFraction).coerceIn(0f, 1f)

    fun neighborOffset(offsetFraction: Float): Float = offsetFraction * neighborFollowRatio

    fun actionForRelease(offsetFraction: Float, velocityFractionPerSecond: Float = 0f): QuickAction? = when {
        offsetFraction >= revealFraction -> QuickAction.Edit
        offsetFraction <= -revealFraction -> QuickAction.Return
        velocityFractionPerSecond >= flingVelocityFractionPerSecond -> QuickAction.Edit
        velocityFractionPerSecond <= -flingVelocityFractionPerSecond -> QuickAction.Return
        else -> null
    }
}

data class ReviewGestureState(
    val axis: GestureAxis? = null,
    val dragging: Boolean = false,
    val offsetFraction: Float = 0f,
    val tiltDegrees: Float = 0f,
    val neighborProgress: Float = 0f,
    val neighborOffsetFraction: Float = 0f,
    val revealedAction: QuickAction? = null,
    val velocityFractionPerSecond: Float = 0f,
    val hapticPulses: Int = 0,
)

/**
 * Pure, framework-free gesture state machine shared by phone cards and tests.
 * Width is normalised to a fraction so behavior is identical across densities.
 */
class ReviewGestureController(
    var reduceMotion: Boolean = false,
    val config: ReviewGestureConfig = ReviewGestureConfig(),
) {
    var state: ReviewGestureState = ReviewGestureState()
        private set

    private var widthPx: Float = 1f
    private var startFraction: Float = 0f
    private var accumulatedX: Float = 0f
    private var accumulatedY: Float = 0f
    private var velocity: Float = 0f
    private var lastSampleTime: Long? = null
    private var lastSampleOffset: Float = 0f
    private var hapticPulses: Int = 0
    private var editArmed: Boolean = false
    private var returnArmed: Boolean = false

    /**
     * Begins (or interrupts) a drag at the current visual offset. A running
     * settle animation can be cancelled and continued from this exact frame,
     * optionally carrying its current velocity into the new gesture.
     */
    fun beginTouch(
        widthPx: Float,
        startOffsetFraction: Float? = null,
        timestampMillis: Long? = null,
        startVelocityFractionPerSecond: Float = 0f,
    ) {
        this.widthPx = widthPx.coerceAtLeast(1f)
        val start = startOffsetFraction ?: state.offsetFraction
        startFraction = start
        accumulatedX = 0f
        accumulatedY = 0f
        velocity = clampVelocity(startVelocityFractionPerSecond)
        lastSampleTime = timestampMillis
        lastSampleOffset = start
        editArmed = start >= config.revealFraction
        returnArmed = start <= -config.revealFraction
        state = buildState(
            axis = null,
            dragging = true,
            offsetFraction = start,
            revealedAction = null,
        )
    }

    fun dragBy(dx: Float, dy: Float, timestampMillis: Long? = null): ReviewGestureState {
        accumulatedX += dx
        accumulatedY += dy
        val axis = state.axis ?: detectAxis()
        if (axis == null) return state
        if (axis == GestureAxis.Vertical) {
            velocity = 0f
            state = buildState(
                axis = GestureAxis.Vertical,
                dragging = true,
                offsetFraction = 0f,
                revealedAction = null,
            )
            return state
        }
        val raw = startFraction + accumulatedX / widthPx
        val offset = config.damp(raw)
        updateVelocity(offset, timestampMillis)
        updateHaptics(offset)
        state = buildState(
            axis = GestureAxis.Horizontal,
            dragging = true,
            offsetFraction = offset,
            revealedAction = null,
        )
        return state
    }

    fun release(timestampMillis: Long? = null): ReviewRelease {
        if (state.axis != GestureAxis.Horizontal) {
            velocity = 0f
            state = buildState(axis = state.axis, dragging = false, offsetFraction = 0f, revealedAction = null)
            return ReviewRelease.Ignored
        }
        // A pause before lifting the finger should not keep stale fling momentum.
        val lastSample = lastSampleTime
        if (timestampMillis != null && lastSample != null && timestampMillis - lastSample > 120L) {
            velocity = 0f
        }
        val action = config.actionForRelease(state.offsetFraction, velocity)
        if (action == QuickAction.Edit && !editArmed) {
            editArmed = true
            hapticPulses++
        } else if (action == QuickAction.Return && !returnArmed) {
            returnArmed = true
            hapticPulses++
        }
        state = state.copy(
            dragging = false,
            revealedAction = action,
            velocityFractionPerSecond = velocity,
            hapticPulses = hapticPulses,
        )
        return if (action == null) {
            ReviewRelease.Rebound(state.offsetFraction, velocity)
        } else {
            ReviewRelease.Reveal(action, state.offsetFraction, velocity)
        }
    }

    /** Called frame-by-frame by the UI while it animates a rebound or reveal. */
    fun animateOffset(offsetFraction: Float, timestampMillis: Long? = null) {
        if (timestampMillis != null && lastSampleTime != null) {
            val dt = timestampMillis - lastSampleTime!!
            if (dt > 0L) {
                velocity = clampVelocity((offsetFraction - lastSampleOffset) / (dt / 1000f))
            }
        }
        if (timestampMillis != null) {
            lastSampleTime = timestampMillis
            lastSampleOffset = offsetFraction
        }
        state = buildState(
            axis = state.axis,
            dragging = false,
            offsetFraction = offsetFraction,
            revealedAction = state.revealedAction,
        )
    }

    /** Final resting frame; reduced-motion mode uses this directly without animation. */
    fun settle(action: QuickAction?) {
        val offset = action?.let(::settledOffset) ?: 0f
        velocity = 0f
        editArmed = action == QuickAction.Edit
        returnArmed = action == QuickAction.Return
        state = buildState(
            axis = null,
            dragging = false,
            offsetFraction = offset,
            revealedAction = action,
        )
    }

    fun settledOffset(action: QuickAction): Float =
        if (action == QuickAction.Edit) config.settledFraction else -config.settledFraction

    private fun updateVelocity(offset: Float, timestampMillis: Long?) {
        if (timestampMillis != null) {
            val previous = lastSampleTime
            if (previous != null) {
                val dt = timestampMillis - previous
                if (dt > 0L) {
                    velocity = clampVelocity((offset - lastSampleOffset) / (dt / 1000f))
                }
            }
            lastSampleTime = timestampMillis
            lastSampleOffset = offset
        }
    }

    private fun clampVelocity(value: Float): Float =
        value.coerceIn(
            -config.maxVelocityFractionPerSecond,
            config.maxVelocityFractionPerSecond,
        )

    /** Hysteresis: one pulse when entering the reveal zone, re-armed only after leaving it. */
    private fun updateHaptics(offsetFraction: Float) {
        val releaseBound = config.hapticReleaseFraction
        if (offsetFraction >= config.revealFraction && !editArmed) {
            editArmed = true
            hapticPulses++
        } else if (offsetFraction <= releaseBound && editArmed) {
            editArmed = false
        }
        if (offsetFraction <= -config.revealFraction && !returnArmed) {
            returnArmed = true
            hapticPulses++
        } else if (offsetFraction >= -releaseBound && returnArmed) {
            returnArmed = false
        }
    }

    private fun detectAxis(): GestureAxis? {
        val slop = config.touchSlopFraction * widthPx
        if (accumulatedX * accumulatedX + accumulatedY * accumulatedY < slop * slop) return null
        return if (abs(accumulatedX) >= abs(accumulatedY)) {
            GestureAxis.Horizontal
        } else {
            GestureAxis.Vertical
        }
    }

    private fun buildState(
        axis: GestureAxis?,
        dragging: Boolean,
        offsetFraction: Float,
        revealedAction: QuickAction?,
    ): ReviewGestureState {
        if (reduceMotion) {
            return ReviewGestureState(
                axis = axis,
                dragging = dragging,
                offsetFraction = offsetFraction,
                tiltDegrees = 0f,
                neighborProgress = 0f,
                neighborOffsetFraction = 0f,
                revealedAction = revealedAction,
                velocityFractionPerSecond = velocity,
                hapticPulses = hapticPulses,
            )
        }
        return ReviewGestureState(
            axis = axis,
            dragging = dragging,
            offsetFraction = offsetFraction,
            tiltDegrees = config.tilt(offsetFraction),
            neighborProgress = config.neighborProgress(offsetFraction),
            neighborOffsetFraction = config.neighborOffset(offsetFraction),
            revealedAction = revealedAction,
            velocityFractionPerSecond = velocity,
            hapticPulses = hapticPulses,
        )
    }
}

/**
 * Three-step bottom sheet controller with direct finger tracking, velocity handoff and
 * spring settle. The sheet height is a fraction of the available height (PEEK/HALF/FULL).
 */
class ReviewDrawerController(
    val detents: List<DrawerDetent> = DrawerDetent.entries,
    val flingVelocity: Float = 0.45f,
    val projectionSeconds: Float = 0.12f,
) {
    var state: DrawerState = DrawerState()
        private set

    private var heightPx: Float = 1f
    private var startFraction: Float = DrawerDetent.FULL.fraction
    private var accumulatedY: Float = 0f
    private var velocity: Float = 0f
    private var lastSampleTime: Long? = null
    private var lastSampleFraction: Float = DrawerDetent.FULL.fraction
    private var draggingAllowed: Boolean = true

    fun beginTouch(
        heightPx: Float,
        startFractionOverride: Float? = null,
        timestampMillis: Long? = null,
        startVelocityFractionPerSecond: Float = 0f,
    ) {
        this.heightPx = heightPx.coerceAtLeast(1f)
        val start = (startFractionOverride ?: state.fraction).coerceIn(minFraction(), maxFraction())
        startFraction = start
        accumulatedY = 0f
        velocity = startVelocityFractionPerSecond
        lastSampleTime = timestampMillis
        lastSampleFraction = start
        draggingAllowed = true
        state = state.copy(
            fraction = start,
            dragging = true,
            velocity = startVelocityFractionPerSecond,
            settledDetent = nearestDetent(start),
        )
    }

    fun dragBy(dy: Float, timestampMillis: Long? = null): DrawerState {
        if (!draggingAllowed) return state
        accumulatedY += dy
        val raw = startFraction - accumulatedY / heightPx
        val fraction = dampOverscroll(raw)
        if (timestampMillis != null && lastSampleTime != null) {
            val dt = timestampMillis - lastSampleTime!!
            if (dt > 0L) {
                velocity = (fraction - lastSampleFraction) / (dt / 1000f)
            }
        }
        if (timestampMillis != null) {
            lastSampleTime = timestampMillis
            lastSampleFraction = fraction
        }
        state = state.copy(fraction = fraction, dragging = true, velocity = velocity)
        return state
    }

    fun release(timestampMillis: Long? = null): DrawerRelease {
        val lastSample = lastSampleTime
        if (timestampMillis != null && lastSample != null && timestampMillis - lastSample > 120L) {
            velocity = 0f
        }
        val detent = detentForRelease(state.fraction, velocity)
        state = state.copy(dragging = false, velocity = velocity, settledDetent = detent)
        return DrawerRelease(detent, state.fraction, velocity)
    }

    fun animateFraction(fraction: Float, timestampMillis: Long? = null) {
        if (timestampMillis != null && lastSampleTime != null) {
            val dt = timestampMillis - lastSampleTime!!
            if (dt > 0L) {
                velocity = (fraction - lastSampleFraction) / (dt / 1000f)
            }
        }
        if (timestampMillis != null) {
            lastSampleTime = timestampMillis
            lastSampleFraction = fraction
        }
        state = state.copy(fraction = fraction, dragging = false, velocity = velocity)
    }

    fun settle(detent: DrawerDetent) {
        velocity = 0f
        state = DrawerState(
            fraction = detent.fraction,
            dragging = false,
            velocity = 0f,
            settledDetent = detent,
        )
    }

    fun detentForRelease(fraction: Float, velocity: Float): DrawerDetent {
        val ordered = detents.sortedBy { it.fraction }
        if (ordered.isEmpty()) return DrawerDetent.FULL
        if (abs(velocity) >= flingVelocity) {
            val direction = if (velocity > 0f) 1 else -1
            // Moving up opens (larger fraction); moving down closes (smaller fraction).
            val currentIndex = ordered.indexOf(nearestDetent(fraction)).coerceAtLeast(0)
            val nextIndex = (currentIndex + direction).coerceIn(0, ordered.lastIndex)
            if (nextIndex != currentIndex) return ordered[nextIndex]
        }
        val projected = fraction + velocity * projectionSeconds
        return nearestDetent(projected)
    }

    private fun nearestDetent(fraction: Float): DrawerDetent =
        detents.minByOrNull { abs(it.fraction - fraction) } ?: DrawerDetent.FULL

    private fun minFraction(): Float = detents.minOfOrNull { it.fraction } ?: 0f
    private fun maxFraction(): Float = detents.maxOfOrNull { it.fraction } ?: 1f

    private fun dampOverscroll(raw: Float): Float {
        val min = minFraction()
        val max = maxFraction()
        val slack = 0.14f
        return when {
            raw < min -> min - (min - raw) * 0.25f
            raw > max -> max + (raw - max) * 0.25f
            else -> raw.coerceIn(min - slack * 0.25f, max + slack * 0.25f)
        }
    }
}
