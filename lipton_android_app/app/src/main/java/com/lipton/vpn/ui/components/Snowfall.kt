package com.lipton.vpn.ui.components

import android.animation.ValueAnimator
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.lipton.vpn.ui.theme.LiptonTheme
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private class Flake(random: Random) {
    val x = random.nextFloat()
    val y = random.nextFloat()
    val depth = random.nextFloat()
    val phase = random.nextFloat() * 6.283185f
}

@Composable
internal fun Snowfall() {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val dark = LiptonTheme.colors.isDark
    val flakes = remember { Random(234).let { seed -> List(128) { Flake(seed) } } }
    val crystal = remember {
        Path().apply {
            for (i in 0..5) {
                val angle = i * 1.0471976f
                val x = cos(angle)
                val y = sin(angle)
                moveTo(0f, 0f)
                lineTo(x, y)
                for (d in listOf(-0.2f, 0.2f)) {
                    moveTo(x * .5f, y * .5f)
                    lineTo(x * .73f - y * d, y * .73f + x * d)
                }
            }
        }
    }
    val stroke = remember { Stroke(width = .13f, cap = StrokeCap.Round) }
    // Read only in the draw phase. No screen recomposition on each tick.
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) return@repeatOnLifecycle
            var last = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                if (now - last >= 32_000_000L) {
                    time += (now - last).coerceAtMost(100_000_000L) / 1e9f
                    last = now
                }
            }
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        val t = time
        if (t == 0f) return@Canvas
        val width = size.width / density
        val height = size.height / density
        val count = (width * height / 4200).toInt().coerceIn(24, flakes.size)
        val tint = if (dark) Color(0xFFF2FFFD) else Color(0xFF679AA9)
        for (i in 0 until count) {
            val flake = flakes[i]
            val star = i % 11 == 0
            val z = if (star) .85f else flake.depth
            val y = (flake.y * (height + 20) + t * (16 + z * 39)) % (height + 20) - 10
            val x = width * flake.x + sin(t * (.48f + z * .33f) + flake.phase) * (8 + z * 14)
            val edge = ((y + 6) / 44).coerceIn(0f, 1f) * ((height - y) / 125).coerceIn(0f, 1f)
            val alpha = (.24f + z * .57f) * edge * (if (dark) 1f else .62f)
            val center = Offset(x * density, y * density)
            if (star) {
                val r = (5 + flake.depth * 3) * density
                withTransform({
                    translate(center.x, center.y)
                    rotate(t * 19 + flake.phase * 57, Offset.Zero)
                    scale(r, r, Offset.Zero)
                }) { drawPath(crystal, tint, alpha, style = stroke) }
            } else {
                val r = (.65f + z * 1.38f) * density
                if (z > .72f) drawCircle(tint, r * 2.2f, center, alpha * .12f)
                drawCircle(tint, r, center, alpha)
            }
        }
    }
}
