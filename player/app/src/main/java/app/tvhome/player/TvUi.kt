@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.tvhome.player

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

/**
 * Design system.
 *
 * The look is deliberately restrained: one accent, near-black surfaces, white
 * type, and motion only where it explains focus. On a TV the focus ring *is* the
 * interface, so every interactive surface scales and glows rather than blinking.
 */
object Palette {
    val Background = Color(0xFF05070A)
    val BackgroundSoft = Color(0xFF0A0E14)
    val Surface = Color(0xFF11161F)
    val SurfaceHigh = Color(0xFF1A2130)
    val Elevate = Color(0xFF232C3D)
    val Accent = Color(0xFF4FE3B8)
    val AccentDim = Color(0x334FE3B8)
    val AccentGlow = Color(0x664FE3B8)
    val Violet = Color(0xFF6C5CE7)
    val Text = Color(0xFFF4F7FB)
    val Muted = Color(0xFF8E97A8)
    val Faint = Color(0x1FFFFFFF)
    val Danger = Color(0xFFFF6B7A)
    val Gold = Color(0xFFF7C86B)
}

val Springy = spring<Float>(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)

@Composable
fun AppBackground(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Palette.BackgroundSoft, Palette.Background, Color(0xFF030407))
                )
            )
    ) {
        content()
    }
}

/** Brand mark: letterspaced wordmark with an accent dot, like a channel ident. */
@Composable
fun BrandMark(compact: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "BIZZFY",
            color = Palette.Text,
            fontSize = if (compact) 17.sp else 20.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.SansSerif,
            letterSpacing = 4.sp,
        )
        Spacer(Modifier.width(6.dp))
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(Palette.Accent)
        )
    }
}

@Composable
fun ClockText(color: Color = Palette.Muted) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            now = System.currentTimeMillis()
        }
    }
    Text(
        text = Xmltv.clock(now),
        color = color,
        fontSize = 14.sp,
        letterSpacing = 1.sp,
        fontWeight = FontWeight.Medium,
    )
}

/** Netflix-style top navigation. Focus expands the item; the selector is a thin rule. */
@Composable
fun TopBar(
    current: Screen,
    onSelect: (Screen) -> Unit,
    subtitle: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xF205070A), Color(0xCC05070A), Color(0x0005070A))
                )
            )
            .padding(horizontal = 44.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrandMark()
        Spacer(Modifier.width(38.dp))
        Screen.values().forEach { screen ->
            NavItem(screen.label, current == screen) { onSelect(screen) }
        }
        Spacer(Modifier.weight(1f))
        if (subtitle != null) {
            Text(
                subtitle,
                color = Palette.Muted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 20.dp).width(300.dp),
                textAlign = TextAlign.End,
            )
        }
        ClockText()
    }
}

@Composable
private fun NavItem(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val glow by animateColorAsState(if (focused) Palette.SurfaceHigh else Color.Transparent, tween(140))
    val textColor by animateColorAsState(
        when {
            selected -> Palette.Text
            focused -> Palette.Text
            else -> Palette.Muted
        },
        tween(140)
    )
    val ruleWidth by animateFloatAsState(if (selected) 16f else 0f, tween(160))

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .padding(horizontal = 2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(glow)
            .border(
                width = if (focused) 1.dp else 0.dp,
                color = if (focused) Palette.Accent else Color.Transparent,
                shape = RoundedCornerShape(8.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 15.sp,
            fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Medium,
            letterSpacing = 0.3.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(5.dp))
        Box(
            Modifier
                .width(ruleWidth.dp)
                .height(2.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Palette.Accent)
        )
    }
}

/**
 * The hero: ambient backdrop from the artwork, heavy scrims, and one obvious action.
 * This is the piece that makes the app feel like a streaming service instead of a list.
 */
@Composable
fun HeroPanel(
    kicker: String,
    title: String,
    meta: String?,
    artwork: String?,
    onPrimary: () -> Unit,
    primaryLabel: String,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
    primaryFocus: FocusRequester? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(312.dp)
    ) {
        // Ambient art: enlarged, blurred, low opacity. Missing artwork gets a mesh instead.
        if (!artwork.isNullOrBlank()) {
            AsyncImage(
                model = artwork,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .blur(22.dp)
                    .graphicsLayer {
                        alpha = 0.62f
                        scaleX = 1.18f
                        scaleY = 1.18f
                    }
            )
        }
        // Colour wash guarantees the hero never reads as an empty rectangle.
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Palette.Violet.copy(alpha = 0.32f),
                            Palette.Accent.copy(alpha = 0.10f),
                            Color.Transparent
                        ),
                        radius = 1000f
                    )
                )
        )

        // Accent wash, bottom-up scrim, and a left scrim so type always reads.
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.45f to Palette.Background.copy(alpha = 0.55f),
                        1.0f to Palette.Background
                    )
                )
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0.0f to Palette.Background.copy(alpha = 0.94f),
                        0.55f to Palette.Background.copy(alpha = 0.35f),
                        1.0f to Color.Transparent
                    )
                )
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 48.dp, bottom = 26.dp, end = 48.dp)
                .width(780.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .height(18.dp)
                        .width(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Palette.Accent)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = kicker.uppercase(),
                    color = Palette.Accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.4.sp,
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = title,
                color = Palette.Text,
                fontSize = 42.sp,
                lineHeight = 48.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = (-1).sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta != null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = meta,
                    color = Palette.Muted,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(22.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                PillButton(
                    label = primaryLabel,
                    filled = true,
                    modifier = if (primaryFocus != null) {
                        Modifier.focusRequester(primaryFocus)
                    } else {
                        Modifier
                    },
                    onClick = onPrimary,
                )
                if (secondaryLabel != null && onSecondary != null) {
                    PillButton(secondaryLabel, filled = false, onClick = onSecondary)
                }
            }
        }
    }
}

@Composable
fun PillButton(
    label: String,
    filled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, Springy)
    val bg by animateColorAsState(
        when {
            filled -> if (focused) Color.White else Palette.Text
            focused -> Color(0xFF2C3648)
            else -> Color(0x2BFFFFFF)
        },
        tween(150)
    )
    Box(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .height(46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(
                width = if (focused && !filled) 2.dp else 0.dp,
                color = if (focused && !filled) Palette.Accent else Color.Transparent,
                shape = RoundedCornerShape(10.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 26.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (filled) Color(0xFF07090D) else Palette.Text,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.2.sp,
            maxLines = 1,
        )
    }
}

@Composable
fun SectionHeader(title: String, trailing: String? = null, onTrailing: (() -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 48.dp, end = 48.dp, top = 26.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            color = Palette.Text,
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.2).sp,
        )
        Spacer(Modifier.weight(1f))
        if (trailing != null && onTrailing != null) {
            SmallLink(trailing, onTrailing)
        }
    }
}

@Composable
fun SmallLink(label: String, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Text(
        text = label,
        color = if (focused) Palette.Accent else Palette.Muted,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (focused) Palette.Surface else Color.Transparent)
            .border(
                width = if (focused) 1.dp else 0.dp,
                color = if (focused) Palette.Accent else Color.Transparent,
                shape = RoundedCornerShape(6.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/**
 * A channel or title tile. 16:9 artwork, logo centred when the source is a channel,
 * spring scale and a glow ring on focus, and a hairline progress bar for resumables.
 */
@Composable
fun MediaCard(
    title: String,
    subtitle: String?,
    artwork: String?,
    progress: Float? = null,
    badge: String? = null,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: androidx.compose.ui.unit.Dp = 220.dp,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.055f else 1f, Springy)
    val ring by animateColorAsState(if (focused) Palette.Accent else Color.Transparent, tween(120))
    val surface by animateColorAsState(
        if (focused) Palette.SurfaceHigh else Palette.Surface,
        tween(150)
    )

    Column(
        modifier = modifier
            .width(width)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .padding(bottom = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(width * 0.5625f)
                .clip(RoundedCornerShape(14.dp))
                .background(
                    Brush.linearGradient(listOf(surface, Palette.BackgroundSoft))
                )
                .border(2.dp, ring, RoundedCornerShape(14.dp))
                .onFocusChanged { focused = it.isFocused }
                .focusable()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        ) {
            if (!artwork.isNullOrBlank()) {
                AsyncImage(
                    model = artwork,
                    contentDescription = title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(if (width < 200.dp) 14.dp else 26.dp)
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = initials(title),
                        color = Palette.Accent.copy(alpha = if (focused) 1f else 0.7f),
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 1.sp,
                    )
                }
            }

            if (badge != null) {
                Text(
                    text = badge,
                    color = Color(0xFF07090D),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.6.sp,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Palette.Accent)
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }

            if (progress != null) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(Color(0x66000000))
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .background(Palette.Accent)
                    )
                }
            }
        }
        Spacer(Modifier.height(9.dp))
        Text(
            text = title,
            color = Palette.Text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = if (focused) Palette.Accent else Palette.Muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Category tile: the "browse by group" row, so a big playlist stays navigable. */
@Composable
fun GroupTile(name: String, count: Int, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) 1.045f else 1f, Springy)
    val surface by animateColorAsState(
        if (focused) Palette.SurfaceHigh else Palette.Surface,
        tween(150)
    )
    Box(
        modifier = Modifier
            .width(252.dp)
            .height(104.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(14.dp))
            .background(Brush.linearGradient(listOf(surface, Palette.BackgroundSoft)))
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Palette.Accent else Palette.Faint,
                shape = RoundedCornerShape(14.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
    ) {
        Text(
            text = initials(name),
            color = Color.White.copy(alpha = 0.05f),
            fontSize = 54.sp,
            fontWeight = FontWeight.Black,
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp),
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .width(3.dp)
                .fillMaxHeight()
                .background(Brush.verticalGradient(listOf(Palette.Accent, Palette.Violet)))
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 18.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = name,
                color = Palette.Text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(190.dp),
            )
            Text(
                text = "$count channels",
                color = Palette.Muted,
                fontSize = 11.sp,
            )
        }
    }
}

/** Loading placeholder, so a slow playlist never looks broken. */@Composable
fun SkeletonRow(count: Int = 5) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        repeat(count) {
            Box(
                Modifier
                    .width(220.dp)
                    .height(123.75.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(Palette.Surface, Palette.SurfaceHigh, Palette.Surface)
                        )
                    )
            )
        }
    }
}

@Composable
fun KeyValue(label: String, value: String, warn: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp, vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(label, color = Palette.Muted, fontSize = 13.sp, modifier = Modifier.width(170.dp))
        Text(
            value,
            color = if (warn) Palette.Danger else Palette.Text,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Surface)
            .border(1.dp, Palette.Faint, RoundedCornerShape(16.dp))
            .padding(20.dp)
    ) {
        content()
    }
}

/** Page header used by Live/Guide/Browser/Settings. */
@Composable
fun PageHeader(title: String, subtitle: String? = null) {
    Column(Modifier.padding(start = 48.dp, end = 48.dp, top = 8.dp, bottom = 4.dp)) {
        Text(
            title,
            color = Palette.Text,
            fontSize = 32.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = (-0.6).sp,
        )
        if (subtitle != null) {
            Spacer(Modifier.height(6.dp))
            Text(subtitle, color = Palette.Muted, fontSize = 14.sp, maxLines = 2)
        }
    }
}

fun initials(name: String): String =
    name.split(' ', '.', '-', '_', '|')
        .filter { it.isNotBlank() }
        .take(2)
        .joinToString("") { it.first().uppercase() }
        .ifBlank { "TV" }

fun formatClock(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, totalSeconds % 60)
    else "%d:%02d".format(minutes, totalSeconds % 60)
}
