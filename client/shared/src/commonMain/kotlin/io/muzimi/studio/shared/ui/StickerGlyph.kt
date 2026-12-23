package io.muzimi.studio.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * Self-drawn sticker mascot used on the offline launch screen.
 * No bitmap assets or network resources are required.
 */
@Composable
fun StickerGlyph(
    palette: StudioPalette,
    modifier: Modifier = Modifier,
    description: String = "贴纸主题图标",
) {
    Canvas(
        modifier = modifier.semantics { contentDescription = description },
    ) {
        val unit = size.minDimension
        val originX = (size.width - unit) / 2f
        val originY = (size.height - unit) / 2f

        fun point(x: Float, y: Float): Offset = Offset(originX + x * unit, originY + y * unit)
        fun len(value: Float): Float = value * unit

        val ink = Color(0xFF272D4F)
        val cheek = Color(0x66FF7F9E)

        // Soft offset shadow beneath the sticker.
        drawRoundRect(
            color = palette.cardShadow,
            topLeft = point(0.14f, 0.17f),
            size = Size(len(0.72f), len(0.72f)),
            cornerRadius = CornerRadius(len(0.25f), len(0.25f)),
        )

        // Sticker body with a blue-violet / mint gradient.
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(palette.heroHighlight, palette.primary, palette.secondary),
                start = point(0.13f, 0.09f),
                end = point(0.87f, 0.85f),
            ),
            topLeft = point(0.14f, 0.10f),
            size = Size(len(0.72f), len(0.72f)),
            cornerRadius = CornerRadius(len(0.25f), len(0.25f)),
        )

        // Glossy paper highlight.
        drawRoundRect(
            color = Color.White.copy(alpha = 0.17f),
            topLeft = point(0.20f, 0.15f),
            size = Size(len(0.60f), len(0.24f)),
            cornerRadius = CornerRadius(len(0.16f), len(0.16f)),
        )

        // Die-cut white rim.
        drawRoundRect(
            color = Color.White.copy(alpha = 0.55f),
            topLeft = point(0.175f, 0.135f),
            size = Size(len(0.65f), len(0.65f)),
            cornerRadius = CornerRadius(len(0.22f), len(0.22f)),
            style = Stroke(width = len(0.022f)),
        )

        // Face: eyes, highlights, cheeks and a small smile.
        drawOval(
            color = ink,
            topLeft = point(0.36f, 0.39f),
            size = Size(len(0.07f), len(0.11f)),
        )
        drawOval(
            color = ink,
            topLeft = point(0.57f, 0.39f),
            size = Size(len(0.07f), len(0.11f)),
        )
        drawCircle(color = Color.White.copy(alpha = 0.92f), radius = len(0.018f), center = point(0.385f, 0.415f))
        drawCircle(color = Color.White.copy(alpha = 0.92f), radius = len(0.018f), center = point(0.595f, 0.415f))
        drawOval(
            color = cheek,
            topLeft = point(0.25f, 0.53f),
            size = Size(len(0.12f), len(0.07f)),
        )
        drawOval(
            color = cheek,
            topLeft = point(0.63f, 0.53f),
            size = Size(len(0.12f), len(0.07f)),
        )
        drawArc(
            color = ink,
            startAngle = 25f,
            sweepAngle = 130f,
            useCenter = false,
            topLeft = point(0.43f, 0.49f),
            size = Size(len(0.14f), len(0.11f)),
            style = Stroke(width = len(0.028f), cap = StrokeCap.Round),
        )

        // Sparkles around the sticker.
        drawSparkle(center = point(0.88f, 0.13f), radius = len(0.075f), color = palette.primary.copy(alpha = 0.95f))
        drawSparkle(center = point(0.11f, 0.80f), radius = len(0.048f), color = palette.secondary.copy(alpha = 0.85f))
        drawCircle(
            color = palette.accent.copy(alpha = 0.85f),
            radius = len(0.026f),
            center = point(0.92f, 0.86f),
        )
        drawCircle(
            color = palette.heroHighlight.copy(alpha = 0.75f),
            radius = len(0.020f),
            center = point(0.09f, 0.18f),
        )
    }
}

private fun DrawScope.drawSparkle(
    center: Offset,
    radius: Float,
    color: Color,
) {
    val waist = radius * 0.2f
    val path = Path().apply {
        moveTo(center.x, center.y - radius)
        quadraticTo(center.x + waist, center.y - waist, center.x + radius, center.y)
        quadraticTo(center.x + waist, center.y + waist, center.x, center.y + radius)
        quadraticTo(center.x - waist, center.y + waist, center.x - radius, center.y)
        quadraticTo(center.x - waist, center.y - waist, center.x, center.y - radius)
        close()
    }
    drawPath(path = path, color = color)
}
