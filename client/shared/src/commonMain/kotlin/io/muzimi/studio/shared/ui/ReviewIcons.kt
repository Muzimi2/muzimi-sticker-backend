package io.muzimi.studio.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke

@Composable
fun ArrowRightIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.11f
        drawLine(color, Offset(w * 0.18f, h * 0.5f), Offset(w * 0.80f, h * 0.5f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.56f, h * 0.24f), Offset(w * 0.82f, h * 0.5f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.56f, h * 0.76f), Offset(w * 0.82f, h * 0.5f), sw, StrokeCap.Round)
    }
}

@Composable
fun ArrowLeftIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.11f
        drawLine(color, Offset(w * 0.82f, h * 0.5f), Offset(w * 0.20f, h * 0.5f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.44f, h * 0.24f), Offset(w * 0.18f, h * 0.5f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.44f, h * 0.76f), Offset(w * 0.18f, h * 0.5f), sw, StrokeCap.Round)
    }
}

@Composable
fun ChevronLeftIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.11f
        drawLine(color, Offset(w * 0.62f, h * 0.22f), Offset(w * 0.34f, h * 0.5f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.34f, h * 0.5f), Offset(w * 0.62f, h * 0.78f), sw, StrokeCap.Round)
    }
}

@Composable
fun ChevronRightIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.11f
        drawLine(color, Offset(w * 0.38f, h * 0.22f), Offset(w * 0.66f, h * 0.5f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.5f), Offset(w * 0.38f, h * 0.78f), sw, StrokeCap.Round)
    }
}

@Composable
fun PencilIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.09f
        drawLine(color, Offset(w * 0.24f, h * 0.76f), Offset(w * 0.75f, h * 0.25f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.65f, h * 0.18f), Offset(w * 0.82f, h * 0.35f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.20f, h * 0.80f), Offset(w * 0.31f, h * 0.77f), sw * 0.8f, StrokeCap.Round)
    }
}

@Composable
fun ReturnIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = size.minDimension * 0.10f
        drawLine(color, Offset(w * 0.26f, h * 0.42f), Offset(w * 0.78f, h * 0.42f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.78f, h * 0.42f), Offset(w * 0.78f, h * 0.62f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.78f, h * 0.62f), Offset(w * 0.60f, h * 0.62f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.38f, h * 0.26f), Offset(w * 0.22f, h * 0.42f), sw, StrokeCap.Round)
        drawLine(color, Offset(w * 0.22f, h * 0.42f), Offset(w * 0.38f, h * 0.58f), sw, StrokeCap.Round)
    }
}

@Composable
fun SunIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val r = size.minDimension * 0.19f
        drawCircle(color, r, c)
        val sw = size.minDimension * 0.085f
        repeat(8) { index ->
            val angle = index * 45.0
            val rad = angle * kotlin.math.PI / 180.0
            val start = Offset(
                c.x + (kotlin.math.cos(rad) * size.minDimension * 0.31f).toFloat(),
                c.y + (kotlin.math.sin(rad) * size.minDimension * 0.31f).toFloat(),
            )
            val end = Offset(
                c.x + (kotlin.math.cos(rad) * size.minDimension * 0.42f).toFloat(),
                c.y + (kotlin.math.sin(rad) * size.minDimension * 0.42f).toFloat(),
            )
            drawLine(color, start, end, sw, StrokeCap.Round)
        }
    }
}

@Composable
fun MoonIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val path = Path().apply {
            moveTo(size.width * 0.64f, size.height * 0.16f)
            cubicTo(
                size.width * 0.30f, size.height * 0.22f,
                size.width * 0.22f, size.height * 0.68f,
                size.width * 0.58f, size.height * 0.84f,
            )
            cubicTo(
                size.width * 0.36f, size.height * 0.64f,
                size.width * 0.38f, size.height * 0.34f,
                size.width * 0.64f, size.height * 0.16f,
            )
            close()
        }
        drawPath(path, color)
    }
}

@Composable
fun ClockIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.11f
        drawCircle(color, size.minDimension * 0.38f, Offset(size.width / 2f, size.height / 2f), style = Stroke(sw))
        drawLine(
            color,
            Offset(size.width * 0.5f, size.height * 0.30f),
            Offset(size.width * 0.5f, size.height * 0.53f),
            sw,
            StrokeCap.Round,
        )
        drawLine(
            color,
            Offset(size.width * 0.5f, size.height * 0.53f),
            Offset(size.width * 0.66f, size.height * 0.62f),
            sw,
            StrokeCap.Round,
        )
    }
}

@Composable
fun MoreIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val r = size.minDimension * 0.085f
        val y = size.height / 2f
        drawCircle(color, r, Offset(size.width * 0.24f, y))
        drawCircle(color, r, Offset(size.width * 0.50f, y))
        drawCircle(color, r, Offset(size.width * 0.76f, y))
    }
}

@Composable
fun SettingsIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = size.minDimension * 0.10f
        val xs = listOf(0.18f, 0.52f, 0.84f)
        val ys = listOf(0.30f, 0.68f, 0.42f)
        ys.forEachIndexed { index, y ->
            drawLine(
                color,
                Offset(size.width * 0.12f, size.height * y),
                Offset(size.width * 0.88f, size.height * y),
                sw,
                StrokeCap.Round,
            )
            drawCircle(color, size.minDimension * 0.13f, Offset(size.width * xs[index], size.height * y), style = Stroke(sw))
        }
    }
}

@Composable
fun SparkleIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.08f)
            quadraticTo(w * 0.56f, h * 0.44f, w * 0.92f, h * 0.5f)
            quadraticTo(w * 0.56f, h * 0.56f, w * 0.5f, h * 0.92f)
            quadraticTo(w * 0.44f, h * 0.56f, w * 0.08f, h * 0.5f)
            quadraticTo(w * 0.44f, h * 0.44f, w * 0.5f, h * 0.08f)
            close()
        }
        drawPath(path, color)
    }
}
