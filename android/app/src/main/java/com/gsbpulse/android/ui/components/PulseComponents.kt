package com.gsbpulse.android.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gsbpulse.android.data.AccessPointItem
import com.gsbpulse.android.ui.theme.LocalPulseColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

@Composable
fun TactileCard(
    modifier: Modifier = Modifier,
    accentBarColor: Color? = null,
    borderColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalPulseColors.current
    val shape = RoundedCornerShape(6.dp)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = c.bgPanel,
        border = BorderStroke(1.dp, borderColor ?: c.border),
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            if (accentBarColor != null) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .fillMaxHeight()
                        .background(accentBarColor)
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(14.dp),
                content = content,
            )
        }
    }
}

@Composable
fun <T> SegmentedChoice(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalPulseColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(5.dp))
            .background(c.bgWell)
            .border(1.dp, c.border, RoundedCornerShape(5.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        for ((value, label) in options) {
            val active = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (active) c.olive else Color.Transparent)
                    .clickable { onSelect(value) }
                    .padding(vertical = 8.dp, horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (active) c.primaryButtonFg else c.text2,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun QuotaRingGauge(
    title: String,
    valueText: String,
    unitLabel: String,
    subText: String,
    percentRemaining: Float,
    accentColor: Color,
    modifier: Modifier = Modifier,
    ringSize: Dp = 114.dp,
) {
    val c = LocalPulseColors.current
    val animatedSweep by animateFloatAsState(
        targetValue = (percentRemaining.coerceIn(0f, 100f) / 100f) * 360f,
        animationSpec = tween(durationMillis = 650),
        label = "quotaSweep",
    )

    TactileCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title.uppercase(),
                color = c.text2,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
                maxLines = 1,
            )
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier.size(ringSize),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokePx = 11.dp.toPx()
                    val pad = strokePx / 2f
                    val arcSize = Size(size.width - strokePx, size.height - strokePx)
                    drawArc(
                        color = c.bgWell,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(pad, pad),
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round),
                    )
                    if (animatedSweep > 1f) {
                        drawArc(
                            color = accentColor,
                            startAngle = -90f,
                            sweepAngle = animatedSweep,
                            useCenter = false,
                            topLeft = Offset(pad, pad),
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round),
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = valueText,
                        color = c.text1,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        text = unitLabel,
                        color = c.text3,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = subText,
                color = c.text2,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun LiveSonarRadar(
    aps: List<AccessPointItem>,
    selectedBssid: String?,
    onSelectAp: (AccessPointItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalPulseColors.current
    val infinite = rememberInfiniteTransition(label = "sonar")
    val sweepDeg by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweepDeg",
    )
    val pulseFrac by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulseFrac",
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(250.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(c.bgWell)
            .border(1.dp, c.border, RoundedCornerShape(6.dp))
            .pointerInput(aps) {
                detectTapGestures { offset ->
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val rMax = (minOf(size.width, size.height) * 0.43f)
                    val hit = aps.minByOrNull { ap ->
                        val bx = cx + ap.radarX * rMax
                        val by = cy + ap.radarY * rMax
                        hypot((offset.x - bx).toDouble(), (offset.y - by).toDouble())
                    }
                    if (hit != null) {
                        val bx = cx + hit.radarX * rMax
                        val by = cy + hit.radarY * rMax
                        if (hypot((offset.x - bx).toDouble(), (offset.y - by).toDouble()) <= 54.0) {
                            onSelectAp(hit)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val rMax = minOf(size.width, size.height) * 0.43f

            // Concentric rings
            for (frac in listOf(0.33f, 0.66f, 1.0f)) {
                drawCircle(
                    color = c.border,
                    radius = rMax * frac,
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            // Crosshairs
            drawLine(c.border, Offset(cx - rMax, cy), Offset(cx + rMax, cy), strokeWidth = 1.dp.toPx())
            drawLine(c.border, Offset(cx, cy - rMax), Offset(cx, cy + rMax), strokeWidth = 1.dp.toPx())

            // Expanding sonar pulse ring
            drawCircle(
                color = c.olive.copy(alpha = (1f - pulseFrac) * 0.55f),
                radius = 10f + pulseFrac * (rMax - 10f),
                center = Offset(cx, cy),
                style = Stroke(width = 2.dp.toPx()),
            )

            // Sweeping beam trail
            for (trail in 0..36 step 4) {
                val deg = (sweepDeg - trail - 90f) * (PI / 180.0)
                val alpha = (1f - trail / 40f) * 0.38f
                drawLine(
                    color = c.olive.copy(alpha = alpha),
                    start = Offset(cx, cy),
                    end = Offset(
                        cx + (rMax * cos(deg)).toFloat(),
                        cy + (rMax * sin(deg)).toFloat(),
                    ),
                    strokeWidth = 2.5.dp.toPx(),
                )
            }

            // AP blips
            for (ap in aps.take(18)) {
                val bx = cx + ap.radarX * rMax
                val by = cy + ap.radarY * rMax
                val isSel = ap.bssid == selectedBssid
                val color = when {
                    ap.isCurrent -> c.olive
                    ap.recommended -> c.brass
                    ap.is5Ghz && ap.isGsb -> c.olive
                    ap.isGsb -> c.steel
                    else -> c.text3
                }
                val rad = when {
                    isSel || ap.recommended || ap.isCurrent -> 7.dp.toPx()
                    ap.isGsb -> 5.5.dp.toPx()
                    else -> 4.dp.toPx()
                }
                if (ap.recommended || isSel) {
                    drawCircle(
                        color = if (isSel) c.text1 else c.brass,
                        radius = rad + 6.dp.toPx(),
                        center = Offset(bx, by),
                        style = Stroke(width = 1.8.dp.toPx()),
                    )
                }
                drawCircle(color = color, radius = rad, center = Offset(bx, by))
            }

            // Center device dot
            drawCircle(color = c.text1, radius = 5.dp.toPx(), center = Offset(cx, cy))
            drawCircle(
                color = c.brass,
                radius = 5.dp.toPx(),
                center = Offset(cx, cy),
                style = Stroke(width = 2.dp.toPx()),
            )
        }
    }
}

@Composable
fun StatusDot(color: Color, size: Dp = 10.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(color)
    )
}
