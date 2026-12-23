package io.muzimi.studio.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.muzimi.studio.shared.review.ReviewDraft

enum class MascotKind { OrangeHatCat, Penguin, Bunny, Bear, Frog, Fox, Chick, Seal }

/** Maps a draft's real character name to the matching mascot; falls back to a seeded kind. */
fun mascotKindFor(characterName: String, seed: Int = 0): MascotKind = when {
    characterName.contains("猫") -> MascotKind.OrangeHatCat
    characterName.contains("企鹅") || characterName.contains("鹅") -> MascotKind.Penguin
    characterName.contains("兔") -> MascotKind.Bunny
    characterName.contains("熊") -> MascotKind.Bear
    characterName.contains("蛙") -> MascotKind.Frog
    characterName.contains("狐") || characterName.contains("狸") -> MascotKind.Fox
    characterName.contains("鸡") || characterName.contains("鸟") -> MascotKind.Chick
    characterName.contains("海豹") || characterName.contains("豹") -> MascotKind.Seal
    else -> MascotKind.entries[((seed % MascotKind.entries.size) + MascotKind.entries.size) % MascotKind.entries.size]
}

/** Static 4 x 2 preview grid drawn entirely with Canvas; no bitmaps, no network. */
@Composable
fun StickerGrid(
    draft: ReviewDraft,
    palette: StudioPalette,
    modifier: Modifier = Modifier,
    gap: Dp = 6.dp,
    corner: Dp = 14.dp,
) {
    val seed = draft.previewSeed
    val kind = mascotKindFor(draft.summary.characterName, seed)
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        repeat(2) { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                repeat(4) { column ->
                    val cell = row * 4 + column
                    val expression = (seed + cell) % 5
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(corner))
                            .background(palette.previewCell),
                        contentAlignment = Alignment.Center,
                    ) {
                        MascotArt(
                            kind = kind,
                            expression = expression,
                            variant = cell,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MascotArt(
    kind: MascotKind,
    expression: Int,
    variant: Int = 0,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val unit = size.minDimension
        val ox = (size.width - unit) / 2f
        val oy = (size.height - unit) / 2f
        fun pt(x: Float, y: Float) = Offset(ox + x * unit, oy + y * unit)
        fun len(v: Float) = v * unit

        val tilts = floatArrayOf(-5f, 4f, 0f, -3f, 5f, -4f, 3f, 0f)
        val accents = listOf(
            Color(0xFFF59A3D), Color(0xFF5FC9B5), Color(0xFFE86A92), Color(0xFF7C8CF8),
            Color(0xFFE9B93F), Color(0xFF6BBF6B), Color(0xFFA77BE0), Color(0xFF4FA8D8),
        )
        val v = ((variant % 8) + 8) % 8
        val tilt = tilts[v]
        val accent = accents[v]
        val accessory = v % 4

        rotate(degrees = tilt, pivot = center) {
            drawMascotUnit(expression, kind, ::pt, ::len)
            drawAccessory(accessory, accent, ::pt, ::len)
        }
    }
}

@Suppress("LongMethod")
private fun DrawScope.drawMascotUnit(
    expression: Int,
    kind: MascotKind,
    pt: (Float, Float) -> Offset,
    len: (Float) -> Float,
) {
    fun oval(color: Color, l: Float, t: Float, w: Float, h: Float) {
        drawOval(color = color, topLeft = pt(l, t), size = Size(len(w), len(h)))
    }
    fun arc(color: Color, l: Float, t: Float, w: Float, h: Float, start: Float, sweep: Float, sw: Float) {
        drawArc(
            color = color,
            startAngle = start,
            sweepAngle = sweep,
            useCenter = false,
            topLeft = pt(l, t),
            size = Size(len(w), len(h)),
            style = Stroke(width = len(sw), cap = StrokeCap.Round),
        )
    }
    fun triangle(color: Color, a: Offset, b: Offset, c: Offset) {
        val path = Path().apply {
            moveTo(a.x, a.y)
            lineTo(b.x, b.y)
            lineTo(c.x, c.y)
            close()
        }
        drawPath(path, color)
    }
    fun line(color: Color, x1: Float, y1: Float, x2: Float, y2: Float, sw: Float) {
        drawLine(color, pt(x1, y1), pt(x2, y2), strokeWidth = len(sw), cap = StrokeCap.Round)
    }

    val ink = Color(0xFF263047)
    val white = Color(0xFFFFFFFF)
    val pink = Color(0xFFFF9DB4)
    val orange = Color(0xFFF59A3D)
    val deepOrange = Color(0xFFD9741E)

    // Ground shadow shared by all mascots.
    oval(Color(0x18303A5C), 0.22f, 0.80f, 0.56f, 0.10f)

    fun face(expressionId: Int, leftX: Float, rightX: Float, eyeY: Float, scale: Float = 1f) {
        val eyeW = 0.075f * scale
        val eyeH = 0.09f * scale
        when (expressionId) {
            0 -> {
                arc(ink, leftX - eyeW / 2f, eyeY - 0.015f, eyeW, eyeH * 0.65f, 180f, 180f, 0.026f)
                arc(ink, rightX - eyeW / 2f, eyeY - 0.015f, eyeW, eyeH * 0.65f, 180f, 180f, 0.026f)
                arc(ink, 0.455f, 0.53f, 0.09f, 0.07f, 20f, 140f, 0.024f)
            }
            1 -> {
                arc(ink, leftX - eyeW / 2f, eyeY - 0.015f, eyeW, eyeH * 0.65f, 180f, 180f, 0.026f)
                oval(ink, rightX - eyeW / 2.8f, eyeY - eyeH / 2f, eyeW * 0.72f, eyeH)
                drawCircle(Color.White, len(0.012f), pt(rightX - 0.006f, eyeY - 0.018f))
                arc(ink, 0.45f, 0.54f, 0.10f, 0.06f, 20f, 140f, 0.024f)
            }
            2 -> {
                oval(ink, leftX - eyeW / 2f, eyeY - eyeH / 2.1f, eyeW * 0.85f, eyeH)
                oval(ink, rightX - eyeW / 2f, eyeY - eyeH / 2.1f, eyeW * 0.85f, eyeH)
                drawCircle(Color.White, len(0.011f), pt(leftX - 0.006f, eyeY - 0.018f))
                drawCircle(Color.White, len(0.011f), pt(rightX - 0.006f, eyeY - 0.018f))
                oval(ink, 0.475f, 0.56f, 0.05f, 0.06f)
            }
            3 -> {
                line(ink, leftX - eyeW / 2f, eyeY, leftX + eyeW / 2f, eyeY, 0.026f)
                line(ink, rightX - eyeW / 2f, eyeY, rightX + eyeW / 2f, eyeY, 0.026f)
                line(ink, 0.48f, 0.575f, 0.52f, 0.575f, 0.022f)
            }
            else -> {
                oval(ink, leftX - eyeW / 2.2f, eyeY - eyeH / 2f, eyeW * 0.72f, eyeH)
                oval(ink, rightX - eyeW / 2.2f, eyeY - eyeH / 2f, eyeW * 0.72f, eyeH)
                drawCircle(Color.White, len(0.014f), pt(leftX - 0.008f, eyeY - 0.020f))
                drawCircle(Color.White, len(0.014f), pt(rightX - 0.008f, eyeY - 0.020f))
                arc(ink, 0.445f, 0.535f, 0.11f, 0.085f, 15f, 150f, 0.025f)
            }
        }
        oval(Color(0x55FF8AA5), leftX - 0.10f, eyeY + 0.075f, 0.08f, 0.045f)
        oval(Color(0x55FF8AA5), rightX + 0.02f, eyeY + 0.075f, 0.08f, 0.045f)
    }

    when (kind) {
        MascotKind.OrangeHatCat -> {
            triangle(white, pt(0.30f, 0.38f), pt(0.29f, 0.16f), pt(0.45f, 0.28f))
            triangle(white, pt(0.70f, 0.38f), pt(0.71f, 0.16f), pt(0.55f, 0.28f))
            triangle(Color(0xFFFFD5DD), pt(0.32f, 0.34f), pt(0.315f, 0.21f), pt(0.41f, 0.29f))
            triangle(Color(0xFFFFD5DD), pt(0.68f, 0.34f), pt(0.685f, 0.21f), pt(0.59f, 0.29f))
            oval(white, 0.22f, 0.26f, 0.56f, 0.54f)
            // Orange hat.
            oval(deepOrange, 0.25f, 0.20f, 0.52f, 0.11f)
            drawRoundRect(
                color = orange,
                topLeft = pt(0.33f, 0.09f),
                size = Size(len(0.30f), len(0.18f)),
                cornerRadius = CornerRadius(len(0.09f), len(0.09f)),
            )
            drawRoundRect(
                color = Color(0x55FFFFFF),
                topLeft = pt(0.365f, 0.115f),
                size = Size(len(0.09f), len(0.06f)),
                cornerRadius = CornerRadius(len(0.03f), len(0.03f)),
            )
            drawCircle(orange, len(0.035f), pt(0.635f, 0.10f))
            face(expression, 0.39f, 0.61f, 0.49f)
            line(ink, 0.47f, 0.55f, 0.42f, 0.59f, 0.012f)
            line(ink, 0.53f, 0.55f, 0.58f, 0.59f, 0.012f)
            line(ink, 0.27f, 0.54f, 0.15f, 0.52f, 0.012f)
            line(ink, 0.27f, 0.58f, 0.15f, 0.61f, 0.012f)
            line(ink, 0.73f, 0.54f, 0.85f, 0.52f, 0.012f)
            line(ink, 0.73f, 0.58f, 0.85f, 0.61f, 0.012f)
        }
        MascotKind.Penguin -> {
            oval(Color(0xFF2F3B50), 0.20f, 0.16f, 0.60f, 0.70f)
            oval(Color(0xFFF7F9FF), 0.29f, 0.30f, 0.42f, 0.49f)
            oval(orange, 0.20f, 0.81f, 0.19f, 0.08f)
            oval(orange, 0.61f, 0.81f, 0.19f, 0.08f)
            face(expression, 0.41f, 0.59f, 0.45f, 0.9f)
            triangle(orange, pt(0.45f, 0.51f), pt(0.55f, 0.51f), pt(0.50f, 0.60f))
            drawRoundRect(
                color = Color(0xFF5FC9B5),
                topLeft = pt(0.27f, 0.61f),
                size = Size(len(0.46f), len(0.09f)),
                cornerRadius = CornerRadius(len(0.04f), len(0.04f)),
            )
            drawRoundRect(
                color = Color(0xFF3CA893),
                topLeft = pt(0.43f, 0.64f),
                size = Size(len(0.08f), len(0.19f)),
                cornerRadius = CornerRadius(len(0.03f), len(0.03f)),
            )
            drawRoundRect(
                color = Color(0xFF4FB7A2),
                topLeft = pt(0.20f, 0.26f),
                size = Size(len(0.16f), len(0.06f)),
                cornerRadius = CornerRadius(len(0.03f), len(0.03f)),
            )
        }
        MascotKind.Bunny -> {
            oval(white, 0.30f, 0.04f, 0.16f, 0.34f)
            oval(white, 0.54f, 0.04f, 0.16f, 0.34f)
            oval(Color(0xFFFFD0DB), 0.345f, 0.10f, 0.07f, 0.22f)
            oval(Color(0xFFFFD0DB), 0.585f, 0.10f, 0.07f, 0.22f)
            oval(Color(0xFFFDFDFF), 0.23f, 0.30f, 0.54f, 0.48f)
            face(expression, 0.39f, 0.61f, 0.49f)
            oval(pink, 0.475f, 0.555f, 0.05f, 0.035f)
            line(ink, 0.50f, 0.59f, 0.50f, 0.63f, 0.014f)
            arc(ink, 0.46f, 0.60f, 0.04f, 0.04f, 0f, 180f, 0.018f)
            arc(ink, 0.50f, 0.60f, 0.04f, 0.04f, 0f, 180f, 0.018f)
        }
        MascotKind.Bear -> {
            drawCircle(Color(0xFF9C6A45), len(0.13f), pt(0.29f, 0.27f))
            drawCircle(Color(0xFF9C6A45), len(0.13f), pt(0.71f, 0.27f))
            drawCircle(Color(0xFFD8A97C), len(0.07f), pt(0.29f, 0.27f))
            drawCircle(Color(0xFFD8A97C), len(0.07f), pt(0.71f, 0.27f))
            oval(Color(0xFFB27B52), 0.23f, 0.26f, 0.54f, 0.52f)
            oval(Color(0xFFF2D8BA), 0.38f, 0.49f, 0.24f, 0.19f)
            face(expression, 0.39f, 0.61f, 0.47f)
            oval(ink, 0.475f, 0.535f, 0.05f, 0.035f)
            arc(ink, 0.455f, 0.57f, 0.05f, 0.04f, 0f, 180f, 0.018f)
            arc(ink, 0.495f, 0.57f, 0.05f, 0.04f, 0f, 180f, 0.018f)
        }
        MascotKind.Frog -> {
            drawCircle(Color(0xFF7ECB73), len(0.13f), pt(0.34f, 0.28f))
            drawCircle(Color(0xFF7ECB73), len(0.13f), pt(0.66f, 0.28f))
            oval(Color(0xFF8AD97E), 0.18f, 0.28f, 0.64f, 0.48f)
            oval(Color(0xFFB9ECA9), 0.31f, 0.55f, 0.38f, 0.16f)
            drawCircle(Color.White, len(0.085f), pt(0.34f, 0.29f))
            drawCircle(Color.White, len(0.085f), pt(0.66f, 0.29f))
            face(expression, 0.34f, 0.66f, 0.29f, 0.82f)
            arc(ink, 0.40f, 0.53f, 0.20f, 0.09f, 15f, 150f, 0.022f)
        }
        MascotKind.Fox -> {
            triangle(orange, pt(0.25f, 0.42f), pt(0.24f, 0.13f), pt(0.45f, 0.30f))
            triangle(orange, pt(0.75f, 0.42f), pt(0.76f, 0.13f), pt(0.55f, 0.30f))
            triangle(Color(0xFF5A3A2D), pt(0.27f, 0.33f), pt(0.26f, 0.18f), pt(0.39f, 0.29f))
            triangle(Color(0xFF5A3A2D), pt(0.73f, 0.33f), pt(0.74f, 0.18f), pt(0.61f, 0.29f))
            oval(orange, 0.22f, 0.28f, 0.56f, 0.50f)
            oval(Color(0xFFFFF5E8), 0.34f, 0.51f, 0.32f, 0.25f)
            face(expression, 0.39f, 0.61f, 0.47f)
            oval(ink, 0.475f, 0.585f, 0.05f, 0.035f)
            arc(ink, 0.46f, 0.61f, 0.08f, 0.04f, 0f, 180f, 0.016f)
        }
        MascotKind.Chick -> {
            line(deepOrange, 0.50f, 0.19f, 0.47f, 0.11f, 0.025f)
            line(deepOrange, 0.50f, 0.19f, 0.55f, 0.11f, 0.025f)
            oval(Color(0xFFFFD75E), 0.22f, 0.19f, 0.56f, 0.58f)
            oval(Color(0xFFFFE99A), 0.33f, 0.44f, 0.34f, 0.27f)
            oval(Color(0xFFFFC63D), 0.13f, 0.50f, 0.16f, 0.19f)
            oval(Color(0xFFFFC63D), 0.71f, 0.50f, 0.16f, 0.19f)
            face(expression, 0.39f, 0.61f, 0.46f)
            triangle(orange, pt(0.45f, 0.53f), pt(0.55f, 0.53f), pt(0.50f, 0.62f))
            line(deepOrange, 0.44f, 0.77f, 0.44f, 0.84f, 0.022f)
            line(deepOrange, 0.56f, 0.77f, 0.56f, 0.84f, 0.022f)
        }
        MascotKind.Seal -> {
            oval(Color(0xFF8FA9C9), 0.19f, 0.28f, 0.62f, 0.52f)
            oval(Color(0xFFDCE8F7), 0.31f, 0.48f, 0.38f, 0.28f)
            oval(Color(0xFF7C97B9), 0.12f, 0.62f, 0.16f, 0.12f)
            oval(Color(0xFF7C97B9), 0.72f, 0.62f, 0.16f, 0.12f)
            face(expression, 0.39f, 0.61f, 0.46f)
            oval(ink, 0.475f, 0.555f, 0.05f, 0.035f)
            arc(ink, 0.455f, 0.58f, 0.05f, 0.04f, 0f, 180f, 0.016f)
            arc(ink, 0.495f, 0.58f, 0.05f, 0.04f, 0f, 180f, 0.016f)
            line(ink, 0.32f, 0.56f, 0.21f, 0.54f, 0.011f)
            line(ink, 0.32f, 0.60f, 0.21f, 0.62f, 0.011f)
            line(ink, 0.68f, 0.56f, 0.79f, 0.54f, 0.011f)
            line(ink, 0.68f, 0.60f, 0.79f, 0.62f, 0.011f)
        }
    }
}

/** Small accessory that varies per grid cell: sparkle, heart, bow or sprout. */
private fun DrawScope.drawAccessory(
    accessory: Int,
    accent: Color,
    pt: (Float, Float) -> Offset,
    len: (Float) -> Float,
) {
    fun oval(color: Color, l: Float, t: Float, w: Float, h: Float) {
        drawOval(color = color, topLeft = pt(l, t), size = Size(len(w), len(h)))
    }
    fun triangle(color: Color, a: Offset, b: Offset, c: Offset) {
        val path = Path().apply {
            moveTo(a.x, a.y)
            lineTo(b.x, b.y)
            lineTo(c.x, c.y)
            close()
        }
        drawPath(path, color)
    }
    val ink = Color(0xFF263047)
    when (accessory) {
        0 -> {
            // Sparkle at upper right.
            fun diamond(cx: Float, cy: Float, r: Float) {
                triangle(accent, pt(cx, cy - r), pt(cx + r, cy), pt(cx, cy + r))
                triangle(accent, pt(cx, cy - r), pt(cx - r, cy), pt(cx, cy + r))
            }
            diamond(0.81f, 0.16f, 0.075f)
            diamond(0.70f, 0.09f, 0.04f)
        }
        1 -> {
            // Heart at upper right.
            val red = Color(0xFFF25C7A)
            drawCircle(red, len(0.05f), pt(0.775f, 0.135f))
            drawCircle(red, len(0.05f), pt(0.845f, 0.135f))
            triangle(red, pt(0.730f, 0.165f), pt(0.890f, 0.165f), pt(0.810f, 0.245f))
        }
        2 -> {
            // Bow tie at the neck.
            triangle(accent, pt(0.50f, 0.73f), pt(0.385f, 0.68f), pt(0.385f, 0.78f))
            triangle(accent, pt(0.50f, 0.73f), pt(0.615f, 0.68f), pt(0.615f, 0.78f))
            drawCircle(ink, len(0.035f), pt(0.50f, 0.73f))
        }
        else -> {
            // Sprout leaf at upper left.
            drawLine(ink, pt(0.25f, 0.27f), pt(0.21f, 0.15f), strokeWidth = len(0.02f), cap = StrokeCap.Round)
            oval(accent, 0.11f, 0.08f, 0.12f, 0.08f)
            oval(Color(0xFF7BC97A), 0.21f, 0.04f, 0.12f, 0.08f)
        }
    }
}
