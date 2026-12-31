package com.sharedpool.dnstt.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sharedpool.dnstt.ui.theme.LocalSpColors

// ---------------------------------------------------------------------------
// Cockpit primitives
// ---------------------------------------------------------------------------

@Composable
fun SpCard(
    modifier: Modifier = Modifier,
    padding: Int = 14,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sc = LocalSpColors.current
    val shape = RoundedCornerShape(16.dp)
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = sc.surface,
            contentColor = sc.text,
            border = BorderStroke(1.dp, sc.border),
        ) {
            Column(Modifier.padding(padding.dp), content = content)
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = sc.surface,
            contentColor = sc.text,
            border = BorderStroke(1.dp, sc.border),
        ) {
            Column(Modifier.padding(padding.dp), content = content)
        }
    }
}

@Composable
fun CardHeader(
    title: String,
    modifier: Modifier = Modifier,
    titleStyle: Boolean = true,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val sc = LocalSpColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontSize = if (titleStyle) 13.5.sp else 11.sp,
            fontWeight = FontWeight.Bold,
            color = sc.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing()
    }
}

@Composable
fun Eyebrow(text: String, color: Color = LocalSpColors.current.faint, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        color = color,
        maxLines = 1,
        modifier = modifier,
    )
}

@Composable
fun SpChip(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    soft: Color = color.copy(alpha = 0.14f),
    showDot: Boolean = false,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = soft,
        contentColor = color,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
        ) {
            if (showDot) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(color))
            }
            Text(
                text = text,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun Pill(text: String, color: Color, modifier: Modifier = Modifier) {
    SpChip(text = text, color = color, modifier = modifier)
}

@Composable
fun StatusDot(color: Color, size: Int = 8) {
    Box(
        modifier = Modifier
            .size((size + 5).dp)
            .clip(CircleShape)
            .background(color.copy(alpha = 0.20f)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(size.dp)
                .clip(CircleShape)
                .background(color)
        )
    }
}

enum class SpButtonVariant { Primary, Secondary, Danger, Amber, Ghost }

@Composable
fun SpButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: SpButtonVariant = SpButtonVariant.Secondary,
    enabled: Boolean = true,
    small: Boolean = false,
    pill: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val sc = LocalSpColors.current
    val bg: Color
    val fg: Color
    val borderColor: Color
    when (variant) {
        SpButtonVariant.Primary -> {
            bg = sc.accent
            fg = Color.White
            borderColor = Color.Transparent
        }
        SpButtonVariant.Secondary -> {
            bg = sc.surface
            fg = sc.text
            borderColor = sc.border2
        }
        SpButtonVariant.Danger -> {
            bg = sc.redSoft
            fg = sc.red
            borderColor = sc.red.copy(alpha = 0.45f)
        }
        SpButtonVariant.Amber -> {
            bg = sc.amberSoft
            fg = sc.amber
            borderColor = sc.amber.copy(alpha = 0.45f)
        }
        SpButtonVariant.Ghost -> {
            bg = Color.Transparent
            fg = sc.muted
            borderColor = Color.Transparent
        }
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = if (small) 34.dp else 40.dp),
        shape = if (pill) RoundedCornerShape(20.dp) else RoundedCornerShape(if (small) 10.dp else 12.dp),
        color = if (enabled) bg else bg.copy(alpha = 0.5f),
        contentColor = if (enabled) fg else fg.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = if (small) 11.dp else 14.dp, vertical = 6.dp),
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(15.dp), tint = fg)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = text,
                fontSize = if (small) 12.sp else 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun LinkButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val sc = LocalSpColors.current
    Text(
        text = text,
        color = if (enabled) sc.accentHi else sc.faint,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 2.dp),
    )
}

@Composable
fun SpBar(fraction: Float, color: Color, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    Box(
        modifier
            .height(6.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(sc.surface3)
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(6.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(color)
        )
    }
}

@Composable
fun SpSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    Box(
        modifier
            .size(width = 44.dp, height = 26.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(if (checked) sc.accent else sc.surface3)
            .border(1.dp, if (checked) Color.Transparent else sc.border2, RoundedCornerShape(20.dp))
            .clickable { onCheckedChange(!checked) },
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .padding(horizontal = 3.dp)
                .size(18.dp)
                .clip(CircleShape)
                .background(if (checked) Color.White else sc.muted)
        )
    }
}

@Composable
fun SpTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    mono: Boolean = false,
) {
    val sc = LocalSpColors.current
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(
            color = sc.text,
            fontSize = if (mono) 11.5.sp else 12.5.sp,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
        ),
        cursorBrush = SolidColor(sc.accentHi),
        modifier = modifier.height(36.dp),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(10.dp))
                    .background(sc.surface2)
                    .border(1.dp, sc.border2, RoundedCornerShape(10.dp))
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(placeholder, color = sc.faint, fontSize = 12.sp, maxLines = 1)
                }
                inner()
            }
        },
    )
}

@Composable
fun KvRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    valueColor: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val sc = LocalSpColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = sc.muted,
            fontSize = 12.5.sp,
            maxLines = 1,
            modifier = Modifier.padding(end = 10.dp),
        )
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = value,
                color = valueColor ?: sc.text,
                fontSize = if (mono) 11.5.sp else 12.5.sp,
                fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (trailing != null) {
                Spacer(Modifier.width(6.dp))
                trailing()
            }
        }
    }
}

@Composable
fun CopyButton(text: String, onCopied: (String) -> Unit, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    val clipboard = LocalClipboardManager.current
    Box(
        modifier = modifier
            .size(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(sc.surface2)
            .clickable {
                clipboard.setText(AnnotatedString(text))
                onCopied(text)
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(14.dp)) {
            val st = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val r = CornerRadius(2.dp.toPx())
            drawRoundRect(
                color = sc.muted,
                topLeft = Offset(size.width * 0.34f, size.height * 0.34f),
                size = Size(size.width * 0.58f, size.height * 0.58f),
                cornerRadius = r,
                style = st,
            )
            drawRoundRect(
                color = sc.muted,
                topLeft = Offset(size.width * 0.08f, size.height * 0.08f),
                size = Size(size.width * 0.58f, size.height * 0.58f),
                cornerRadius = r,
                style = st,
            )
        }
    }
}

@Composable
fun SpNote(text: String, warn: Boolean = false, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (warn) sc.amberSoft else sc.surface2,
        contentColor = if (warn) sc.amber else sc.muted,
    ) {
        Text(
            text = text,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
        )
    }
}

@Composable
fun PageHeader(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val sc = LocalSpColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.3).sp,
                color = sc.text,
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = sc.muted,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        actions()
    }
}

@Composable
fun FilterChipsRow(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sc = LocalSpColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { (value, label) ->
            val on = value == selected
            Surface(
                onClick = { onSelect(value) },
                shape = RoundedCornerShape(50),
                color = if (on) sc.accentSoft else sc.surface,
                contentColor = if (on) sc.accentHi else sc.muted,
                border = BorderStroke(
                    1.dp,
                    if (on) sc.accentHi.copy(alpha = 0.40f) else sc.border2,
                ),
            ) {
                Text(
                    text = label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@Composable
fun SpSegmented(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sc = LocalSpColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(sc.surface2)
            .border(1.dp, sc.border, RoundedCornerShape(12.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { (value, label) ->
            val on = value == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (on) sc.surface else Color.Transparent)
                    .clickable { onSelect(value) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (on) sc.text else sc.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
fun StatTile(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color? = null) {
    val sc = LocalSpColors.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(sc.surface2)
            .border(1.dp, sc.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 7.dp),
    ) {
        Text(
            text = label.uppercase(),
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp,
            color = sc.faint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor ?: sc.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

@Composable
fun SparklineChart(
    down: List<Float>,
    up: List<Float>,
    maxLabel: String,
    paused: Boolean,
    modifier: Modifier = Modifier,
) {
    val sc = LocalSpColors.current
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(104.dp)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(sc.accent.copy(alpha = 0.10f), Color.Transparent)))
            .border(1.dp, sc.border, shape)
    ) {
        Canvas(
            Modifier
                .fillMaxSize()
                .padding(start = 6.dp, end = 6.dp, top = 22.dp, bottom = 6.dp)
        ) {
            val w = size.width
            val h = size.height
            fun buildPath(values: List<Float>, maxV: Float): Path {
                val p = Path()
                values.forEachIndexed { i, v ->
                    val x = if (values.size <= 1) 0f else w * i / (values.size - 1)
                    val y = h - (v / maxV).coerceIn(0f, 1f) * (h - 4f) - 2f
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                return p
            }
            if (down.size >= 2) {
                val maxDown = (down.maxOrNull() ?: 0f).coerceAtLeast(1f) * 1.15f
                val line = buildPath(down, maxDown)
                val area = Path().apply {
                    addPath(line)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
                drawPath(area, color = sc.accentHi.copy(alpha = 0.16f))
                drawPath(
                    path = line,
                    color = sc.accentHi,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
            if (up.size >= 2) {
                val maxUp = (up.maxOrNull() ?: 0f).coerceAtLeast(1f) * 1.15f
                drawPath(
                    path = buildPath(up, maxUp),
                    color = sc.blue,
                    style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "THROUGHPUT · LAST 60S",
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
                color = sc.faint,
                modifier = Modifier.weight(1f),
            )
            Text(text = maxLabel, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold, color = sc.faint)
        }
        if (paused) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(sc.bg.copy(alpha = 0.62f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "PAUSED · DISCONNECTED",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                    color = sc.muted,
                )
            }
        }
    }
}

@Composable
fun SpIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = LocalSpColors.current.text,
) {
    val sc = LocalSpColors.current
    Box(
        modifier = modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(sc.surface)
            .border(1.dp, sc.border, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(17.dp))
    }
}

// ---------------------------------------------------------------------------
// Legacy-compatible helpers
// ---------------------------------------------------------------------------

@Composable
fun SectionCard(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    SpCard(modifier = modifier) {
        if (title != null) {
            CardHeader(title = title)
        }
        content()
    }
}

fun isCloneConnected(state: String): Boolean =
    state.equals("running", ignoreCase = true) || state.equals("connected", ignoreCase = true)

fun stateColor(state: String): Color = when (state.lowercase()) {
    "healthy", "connected", "ok", "running" -> Color(0xFF45C486)
    "degraded", "reconnecting", "warning" -> Color(0xFFE3A640)
    "quarantined", "error", "failed" -> Color(0xFFEC6A62)
    "probing", "connecting", "starting" -> Color(0xFF62AEF5)
    else -> Color(0xFF8A969C)
}

fun stateLabel(state: String): String = when (state.lowercase()) {
    "healthy" -> "Healthy"
    "degraded" -> "Degraded"
    "quarantined" -> "Quarantined"
    "probing" -> "Probing"
    "idle" -> "Idle"
    "connected" -> "Connected"
    "running" -> "Connected"
    "connecting" -> "Connecting"
    "reconnecting" -> "Reconnecting"
    "error" -> "Error"
    "stopped" -> "Stopped"
    else -> state.replaceFirstChar { it.uppercase() }
}

@Composable
fun LabeledValue(label: String, value: String, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    Column(modifier) {
        Text(
            text = label.uppercase(),
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            color = sc.faint,
            maxLines = 1,
        )
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = sc.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp),
        )
    }
}

@Composable
fun MiniLabeledValue(label: String, value: String, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    Column(modifier) {
        Text(
            text = label.uppercase(),
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            color = sc.faint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = sc.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MonoText(text: String, modifier: Modifier = Modifier, size: Int = 12) {
    val sc = LocalSpColors.current
    Text(
        text = text,
        modifier = modifier,
        color = sc.text,
        fontFamily = FontFamily.Monospace,
        fontSize = size.sp,
        lineHeight = (size + 4).sp,
    )
}

@Composable
fun IntField(
    label: String,
    value: Int,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            next.trim().toIntOrNull()?.let(onChange)
        },
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = supporting?.let { { Text(it) } },
        modifier = modifier,
    )
}

@Composable
fun LongField(
    label: String,
    value: Long,
    onChange: (Long) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            next.trim().toLongOrNull()?.let(onChange)
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = supporting?.let { { Text(it) } },
        modifier = modifier,
    )
}

@Composable
fun DoubleField(
    label: String,
    value: Double,
    onChange: (Double) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            next.trim().replace(',', '.').toDoubleOrNull()?.let(onChange)
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        supportingText = supporting?.let { { Text(it) } },
        modifier = modifier,
    )
}

/** Generic dropdown selector using a plain button + DropdownMenu (stable APIs). */
@Composable
fun <T> Selector(
    label: String,
    selectedText: String,
    options: List<Pair<T, String>>,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val sc = LocalSpColors.current
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = sc.muted,
        )
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = selectedText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(
                        text = { Text(text) },
                        onClick = {
                            expanded = false
                            onSelect(value)
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String = "Confirm",
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sc = LocalSpColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = sc.surface,
        title = { Text(title, color = sc.text) },
        text = { Text(text, color = sc.muted) },
        confirmButton = {
            TextButton(onClick = { onConfirm() }) {
                Text(confirmLabel, color = if (destructive) sc.red else sc.accentHi)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = sc.muted) } },
    )
}

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initial: String = "",
    confirmLabel: String = "Save",
    singleLine: Boolean = true,
    supporting: String? = null,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sc = LocalSpColors.current
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = sc.surface,
        title = { Text(title, color = sc.text) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(label) },
                singleLine = singleLine,
                supportingText = supporting?.let { { Text(it) } },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text) },
                enabled = text.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun EmptyState(text: String, modifier: Modifier = Modifier) {
    val sc = LocalSpColors.current
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = sc.muted,
        modifier = modifier.padding(vertical = 12.dp),
    )
}

@Composable
fun RowSpacer(width: Int = 8) {
    Spacer(Modifier.width(width.dp))
}

@Composable
fun VerticalSpacer(height: Int = 12) {
    Spacer(Modifier.height(height.dp))
}

@Composable
fun ActionRow(content: @Composable () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
fun AddIconText() = Unit
