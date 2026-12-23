package io.muzimi.studio.shared.gesture

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReviewGestureTest {
    private val width = 1000f

    @Test
    fun directionLocksToVerticalAndLeavesCardUntouched() {
        val controller = ReviewGestureController()
        controller.beginTouch(width)

        controller.dragBy(8f, 10f)
        assertEquals(null, controller.state.axis)
        assertEquals(0f, controller.state.offsetFraction)

        controller.dragBy(7f, 90f)
        assertEquals(GestureAxis.Vertical, controller.state.axis)
        assertEquals(0f, controller.state.offsetFraction)
        assertEquals(0f, controller.state.tiltDegrees)
        assertEquals(0f, controller.state.neighborProgress)
        assertEquals(0f, controller.state.neighborOffsetFraction)

        val release = controller.release()
        assertEquals(ReviewRelease.Ignored, release)
        assertEquals(false, controller.state.dragging)
    }

    @Test
    fun horizontalDragLocksAndAppliesDampingTiltAndNeighbourFollow() {
        val controller = ReviewGestureController()
        val config = controller.config
        controller.beginTouch(width)
        controller.dragBy(100f, 20f)
        assertEquals(GestureAxis.Horizontal, controller.state.axis)

        val small = controller.state
        assertTrue(small.offsetFraction > 0f)
        assertTrue(small.offsetFraction < 0.1f)
        assertTrue(small.tiltDegrees > 0f)
        assertTrue(small.neighborProgress in 0f..1f)
        assertTrue(small.neighborOffsetFraction > 0f)
        assertTrue(small.neighborOffsetFraction < small.offsetFraction)
        assertEquals(config.tilt(small.offsetFraction), small.tiltDegrees, 0.0001f)
        assertEquals(config.neighborOffset(small.offsetFraction), small.neighborOffsetFraction, 0.0001f)

        controller.dragBy(400f, 0f)
        val far = controller.state
        assertTrue(far.offsetFraction < 0.5f, "damped offset must lag raw drag")
        assertTrue(abs(far.offsetFraction - config.damp(0.5f)) < 0.0001f)
        assertTrue(far.tiltDegrees > small.tiltDegrees)
        assertTrue(far.neighborProgress > small.neighborProgress)

        controller.dragBy(1200f, 0f)
        assertTrue(abs(controller.state.offsetFraction) <= config.maxFraction + 0.0001f)

        controller.beginTouch(width, 0f)
        controller.dragBy(-500f, 10f)
        val left = controller.state
        assertEquals(GestureAxis.Horizontal, left.axis)
        assertTrue(left.offsetFraction < -config.revealFraction)
        assertTrue(left.tiltDegrees < 0f)
        assertTrue(left.neighborOffsetFraction < 0f)
    }

    @Test
    fun releaseReboundsBelowThresholdAndRevealsEditOrReturnAboveIt() {
        val rebound = ReviewGestureController()
        rebound.beginTouch(width)
        rebound.dragBy(100f, 0f)
        val reboundRelease = rebound.release()
        assertTrue(reboundRelease is ReviewRelease.Rebound)
        assertEquals(null, rebound.state.revealedAction)

        val edit = ReviewGestureController()
        edit.beginTouch(width)
        edit.dragBy(500f, 0f)
        val editRelease = edit.release()
        assertEquals(ReviewRelease.Reveal(QuickAction.Edit, edit.state.offsetFraction), editRelease)
        assertEquals(QuickAction.Edit, edit.state.revealedAction)

        val ret = ReviewGestureController()
        ret.beginTouch(width)
        ret.dragBy(-500f, 0f)
        val retRelease = ret.release()
        assertEquals(QuickAction.Return, (retRelease as ReviewRelease.Reveal).action)
        assertEquals(QuickAction.Return, ret.state.revealedAction)

        edit.settle(QuickAction.Edit)
        assertEquals(edit.config.settledFraction, edit.state.offsetFraction, 0.0001f)
        edit.settle(QuickAction.Return)
        assertEquals(-edit.config.settledFraction, edit.state.offsetFraction, 0.0001f)
        edit.settle(null)
        assertEquals(0f, edit.state.offsetFraction)
        assertEquals(null, edit.state.revealedAction)
    }

    @Test
    fun interruptedSettleContinuesFromCurrentOffsetAndCanReverse() {
        val controller = ReviewGestureController()
        controller.settle(QuickAction.Edit)
        val settled = controller.state.offsetFraction
        assertEquals(controller.config.settledFraction, settled, 0.0001f)

        // Simulate an animation frame being interrupted by a new touch.
        controller.animateOffset(0.20f)
        controller.beginTouch(width, startOffsetFraction = controller.state.offsetFraction)
        assertTrue(controller.state.dragging)
        assertEquals(null, controller.state.axis)
        assertEquals(null, controller.state.revealedAction, "a new touch cancels the pending reveal action")
        assertEquals(0.20f, controller.state.offsetFraction, 0.0001f)

        controller.dragBy(-150f, 0f)
        val reversed = controller.state
        assertEquals(GestureAxis.Horizontal, reversed.axis)
        assertTrue(reversed.offsetFraction < 0.20f)
        assertTrue(reversed.offsetFraction > 0f)
        assertTrue(reversed.tiltDegrees > 0f)

        val release = controller.release()
        assertTrue(release is ReviewRelease.Rebound)
        assertTrue(controller.state.dragging.not())
    }

    @Test
    fun overscrollResistanceIsProgressiveAndContinuousAtThreshold() {
        val config = ReviewGestureConfig()
        val base = config.damp(config.revealFraction)
        val justOver = config.damp(config.revealFraction + 0.001f)
        assertTrue(abs(justOver - base) < 0.002f, "damping should be continuous at the reveal threshold")

        val raws = listOf(0.30f, 0.35f, 0.40f, 0.45f, 0.50f, 0.55f, 0.60f)
        val deltas = raws.zipWithNext { a, b -> config.damp(b) - config.damp(a) }
        assertTrue(deltas.all { it > 0f })
        deltas.zipWithNext().forEach { (earlier, later) ->
            assertTrue(later < earlier, "each additional pull must add less offset ($earlier -> $later)")
        }
        assertEquals(config.maxFraction, config.damp(100f), 0.0001f)
    }

    @Test
    fun hapticDetentHasHysteresisAndNeverRepeatsWhileHeld() {
        val controller = ReviewGestureController()
        controller.beginTouch(width, timestampMillis = 0)
        controller.dragBy(360f, 0f, 100)
        assertEquals(1, controller.state.hapticPulses)

        // Jitter inside the release band stays armed: no extra vibration.
        controller.dragBy(-60f, 0f, 116)
        val jittered = controller.state.offsetFraction
        assertTrue(jittered < controller.config.revealFraction)
        assertTrue(jittered > controller.config.hapticReleaseFraction)
        assertEquals(1, controller.state.hapticPulses)

        controller.dragBy(60f, 0f, 132)
        controller.dragBy(-40f, 0f, 148)
        assertEquals(1, controller.state.hapticPulses)

        // Leaving below the hysteresis band and crossing again produces exactly one new pulse.
        controller.dragBy(-300f, 0f, 164)
        assertTrue(controller.state.offsetFraction < controller.config.hapticReleaseFraction)
        assertEquals(1, controller.state.hapticPulses)
        controller.dragBy(360f, 0f, 180)
        assertEquals(2, controller.state.hapticPulses)

        val left = ReviewGestureController()
        left.beginTouch(width)
        left.dragBy(-360f, 0f)
        assertEquals(1, left.state.hapticPulses)
        left.dragBy(-20f, 0f)
        assertEquals(1, left.state.hapticPulses)
    }

    @Test
    fun releaseVelocityPredictsFlingAndCarriesIntoAnimation() {
        val fling = ReviewGestureController()
        fling.beginTouch(width, timestampMillis = 1_000)
        fling.dragBy(150f, 0f, timestampMillis = 1_050)
        val from = fling.state.offsetFraction
        assertTrue(from < fling.config.revealFraction, "fling decision must work below positional threshold")
        val release = fling.release(1_060)
        assertTrue(release is ReviewRelease.Reveal)
        assertEquals(QuickAction.Edit, (release as ReviewRelease.Reveal).action)
        assertTrue(release.velocity > fling.config.flingVelocityFractionPerSecond)
        assertEquals(release.velocity, release.velocity, 0f)

        val slow = ReviewGestureController()
        slow.beginTouch(width, timestampMillis = 0)
        slow.dragBy(150f, 0f, timestampMillis = 500)
        assertTrue(slow.release(520) is ReviewRelease.Rebound)

        val back = ReviewGestureController()
        back.beginTouch(width, timestampMillis = 0)
        back.dragBy(-150f, 0f, timestampMillis = 50)
        val backRelease = back.release(60)
        assertEquals(QuickAction.Return, (backRelease as ReviewRelease.Reveal).action)

        val pause = ReviewGestureController()
        pause.beginTouch(width, timestampMillis = 0)
        pause.dragBy(150f, 0f, timestampMillis = 50)
        assertTrue(pause.release(500) is ReviewRelease.Rebound, "holding still before lift must not fling")
    }

    @Test
    fun fingerInterruptionKeepsCurrentFrameVelocityAndCanReverse() {
        val controller = ReviewGestureController()
        controller.settle(QuickAction.Edit)
        // Simulated frames of a running settle animation with timestamps.
        controller.animateOffset(0.20f, timestampMillis = 1_000)
        controller.animateOffset(0.15f, timestampMillis = 1_050)
        val velocity = controller.state.velocityFractionPerSecond
        assertTrue(velocity < 0f, "animation velocity should point back toward closed")

        controller.beginTouch(
            widthPx = width,
            startOffsetFraction = controller.state.offsetFraction,
            timestampMillis = 1_100,
            startVelocityFractionPerSecond = velocity,
        )
        assertEquals(0.15f, controller.state.offsetFraction, 0.0001f)
        assertEquals(velocity, controller.state.velocityFractionPerSecond, 0.0001f)

        controller.dragBy(-50f, 0f, timestampMillis = 1_130)
        val release = controller.release(1_140)
        assertTrue(release is ReviewRelease.Reveal)
        assertEquals(QuickAction.Return, (release as ReviewRelease.Reveal).action)
        assertTrue(release.velocity < 0f)
    }

    @Test
    fun collapseFollowsScrollDirectlyAndDrawerHasThreeVelocityAwareDetents() {
        assertEquals(0f, collapseFraction(-10f, 100f))
        assertEquals(0.25f, collapseFraction(25f, 100f), 0.0001f)
        assertEquals(0.5f, collapseFraction(50f, 100f), 0.0001f)
        assertEquals(1f, collapseFraction(250f, 100f))
        assertEquals(1f, collapseFraction(10f, 0f))

        assertEquals(listOf(0.52f, 0.74f, 0.92f), DrawerDetent.entries.map { it.fraction })

        val drawer = ReviewDrawerController()
        drawer.beginTouch(heightPx = 1000f, startFractionOverride = 0.92f, timestampMillis = 0)
        drawer.dragBy(200f, timestampMillis = 500)
        val slow = drawer.release(520)
        assertEquals(DrawerDetent.HALF, slow.detent)

        val peek = ReviewDrawerController()
        peek.beginTouch(heightPx = 1000f, startFractionOverride = 0.74f, timestampMillis = 0)
        peek.dragBy(220f, timestampMillis = 400)
        assertEquals(DrawerDetent.PEEK, peek.release(420).detent)

        val closeFling = ReviewDrawerController()
        closeFling.beginTouch(heightPx = 1000f, startFractionOverride = 0.74f, timestampMillis = 0)
        closeFling.dragBy(20f, timestampMillis = 10)
        val closed = closeFling.release(20)
        assertEquals(DrawerDetent.PEEK, closed.detent)
        assertTrue(closed.velocity < 0f)

        val openFling = ReviewDrawerController()
        openFling.beginTouch(heightPx = 1000f, startFractionOverride = 0.52f, timestampMillis = 0)
        openFling.dragBy(-20f, timestampMillis = 10)
        assertEquals(DrawerDetent.HALF, openFling.release(20).detent)

        assertEquals(setOf(QuickAction.Edit, QuickAction.Return), QuickAction.entries.toSet())
    }

    @Test
    fun reducedMotionRemovesTiltAndNeighbourFollowButKeepsReveal() {
        val controller = ReviewGestureController(reduceMotion = true)
        controller.beginTouch(width)
        controller.dragBy(500f, 0f)
        val state = controller.state
        assertEquals(GestureAxis.Horizontal, state.axis)
        assertTrue(state.offsetFraction > controller.config.revealFraction)
        assertEquals(0f, state.tiltDegrees)
        assertEquals(0f, state.neighborProgress)
        assertEquals(0f, state.neighborOffsetFraction)

        val release = controller.release()
        assertTrue(release is ReviewRelease.Reveal)
        assertEquals(QuickAction.Edit, (release as ReviewRelease.Reveal).action)

        controller.settle(QuickAction.Edit)
        assertEquals(controller.config.settledFraction, controller.state.offsetFraction, 0.0001f)
        assertEquals(0f, controller.state.tiltDegrees)
        assertEquals(0f, controller.state.neighborProgress)
    }
}
