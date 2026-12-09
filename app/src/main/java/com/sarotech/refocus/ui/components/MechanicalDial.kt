package com.sarotech.refocus.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sarotech.refocus.engine.RefocusParams
import com.sarotech.refocus.ui.theme.BurgundyAccent
import com.sarotech.refocus.ui.theme.GoldAccent
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun DynamicApertureIcon(
    fStop: Float,
    tint: Color = GoldAccent,
    modifier: Modifier = Modifier.size(24.dp)
) {
    val closedFraction by animateFloatAsState(
        targetValue = ((fStop - 0.95f) / (16f - 0.95f)).coerceIn(0f, 1f),
        animationSpec = spring(
            stiffness = Spring.StiffnessMediumLow,
            dampingRatio = Spring.DampingRatioNoBouncy
        ),
        label = "apertureBlades"
    )

    Canvas(modifier = modifier) {
        val radius = size.minDimension / 2f
        val center = Offset(radius, radius)

        drawCircle(
            color = tint,
            radius = radius - 1.4.dp.toPx(),
            style = Stroke(width = 1.5.dp.toPx())
        )

        val innerGap = radius * (0.58f - 0.36f * closedFraction)
        val rotationDeg = closedFraction * 28f
        for (i in 0 until 6) {
            rotate(degrees = i * 60f + rotationDeg, pivot = center) {
                drawLine(
                    color = tint,
                    start = Offset(center.x + innerGap * 0.35f, center.y - innerGap),
                    end = Offset(center.x + radius * 0.80f, center.y - innerGap * 0.18f),
                    strokeWidth = 1.35.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

@Composable
fun MechanicalApertureDial(
    fStops: List<Float> = RefocusParams.F_STOPS,
    selectedIndex: Int,
    onStopChanged: (Int) -> Unit
) {
    val view = LocalView.current
    var dragAccum by remember { mutableFloatStateOf(0f) }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DynamicApertureIcon(fStop = fStops[selectedIndex.coerceIn(0, fStops.lastIndex)])
            Text(
                text = "f/${fStops[selectedIndex.coerceIn(0, fStops.lastIndex)]}",
                color = GoldAccent,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.8.sp
            )
        }

        Spacer(Modifier.height(4.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .pointerInput(selectedIndex) {
                    detectHorizontalDragGestures(
                        onDragEnd = { dragAccum = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccum += dragAmount
                            val stepPx = 38f
                            val deltaSteps = (-dragAccum / stepPx).roundToInt()
                            if (deltaSteps != 0) {
                                val next = (selectedIndex + deltaSteps).coerceIn(0, fStops.lastIndex)
                                if (next != selectedIndex) {
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onStopChanged(next)
                                }
                                dragAccum = 0f
                            }
                        }
                    )
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val centerX = size.width / 2f
                val spacing = 22.dp.toPx()

                for (i in -12..12) {
                    val tickIndex = selectedIndex + i
                    val x = centerX + i * spacing
                    if (x < 24f || x > size.width - 24f) continue

                    val isMajor = tickIndex % 2 == 0
                    val isValid = tickIndex in fStops.indices
                    val alpha = if (isValid) (1f - (abs(i) / 13f)).coerceIn(0.15f, 1f) else 0.08f
                    val tickH = if (isMajor) 15.dp.toPx() else 8.dp.toPx()

                    drawLine(
                        color = if (i == 0) GoldAccent else Color.White.copy(alpha = alpha),
                        start = Offset(x, size.height - tickH),
                        end = Offset(x, size.height),
                        strokeWidth = if (i == 0) 2.2.dp.toPx() else 1.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                drawCircle(
                    color = BurgundyAccent,
                    radius = 3.dp.toPx(),
                    center = Offset(centerX, 4.dp.toPx())
                )
            }
        }
    }
}
