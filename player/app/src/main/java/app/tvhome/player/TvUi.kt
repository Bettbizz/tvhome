@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.tvhome.player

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage

object Palette {
    val Background = Color(0xFF07090D)
    val BackgroundTop = Color(0xFF0B1018)
    val Surface = Color(0xFF151B26)
    val SurfaceHigh = Color(0xFF1D2533)
    val Accent = Color(0xFF2ECCA3)
    val AccentSoft = Color(0x332ECCA3)
    val Blue = Color(0xFF3C78FF)
    val Text = Color(0xFFEEF2F8)
    val Muted = Color(0xFF8A90A0)
    val Danger = Color(0xFFFF6B6B)
}

@Composable
fun AppBackground(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(Palette.BackgroundTop, Palette.Background, Color(0xFF04060A)))
            )
    ) {
        content()
    }
}

@Composable
fun RailItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                when {
                    selected -> Palette.AccentSoft
                    focused -> Palette.SurfaceHigh
                    else -> Color.Transparent
                }
            )
            .border(
                width = if (focused) 2.dp else 0.dp,
                color = if (focused) Palette.Accent else Color.Transparent,
                shape = RoundedCornerShape(12.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = label,
            color = if (selected || focused) Palette.Text else Palette.Muted,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
fun Header(title: String, subtitle: String? = null) {
    Column(modifier = Modifier.padding(start = 8.dp, bottom = 6.dp)) {
        Text(title, color = Palette.Text, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        if (subtitle != null) {
            Spacer(Modifier.height(4.dp))
            Text(subtitle, color = Palette.Muted, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun RowTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = Palette.Text,
        fontSize = 19.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 8.dp, top = 18.dp, bottom = 8.dp),
    )
}

/** A channel tile: logo, name, and what is on right now. Long OK favourites it. */
@Composable
fun ChannelCard(
    channel: Channel,
    programme: Programme?,
    favourite: Boolean,
    onNow: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier = modifier.width(210.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(118.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Palette.Surface)
                .border(
                    width = if (focused) 3.dp else 1.dp,
                    color = if (focused) Palette.Accent else Color(0x1FFFFFFF),
                    shape = RoundedCornerShape(14.dp)
                )
                .onFocusChanged { focused = it.isFocused }
                .focusable()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(14.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (!channel.logo.isNullOrBlank()) {
                AsyncImage(
                    model = channel.logo,
                    contentDescription = channel.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = initials(channel.name),
                    color = Palette.Accent,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            if (favourite) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(9.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Palette.Accent)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            channel.name,
            color = if (focused) Palette.Text else Color(0xFFD6DBE6),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            onNow ?: programme?.title ?: channel.group,
            color = Palette.Muted,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A "keep watching" tile with a progress bar. */
@Composable
fun ResumeCard(
    resume: Resume,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier = modifier.width(210.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(118.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Palette.Surface)
                .border(
                    width = if (focused) 3.dp else 1.dp,
                    color = if (focused) Palette.Accent else Color(0x1FFFFFFF),
                    shape = RoundedCornerShape(14.dp)
                )
                .onFocusChanged { focused = it.isFocused }
                .focusable()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick),
            contentAlignment = Alignment.Center,
        ) {
            if (!resume.logo.isNullOrBlank()) {
                AsyncImage(
                    model = resume.logo,
                    contentDescription = resume.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(14.dp)
                )
            } else {
                Text(
                    text = initials(resume.name),
                    color = Palette.Accent,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color(0x33000000))
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth(0.45f)
                    .height(3.dp)
                    .background(Palette.Accent)
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            resume.name,
            color = if (focused) Palette.Text else Color(0xFFD6DBE6),
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "Resume · ${formatClock(resume.positionMs)}",
            color = Palette.Accent,
            fontSize = 12.sp,
        )
    }
}

@Composable
fun ActionButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = true) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (primary) Palette.Accent else Palette.SurfaceHigh)
            .border(
                width = if (focused) 3.dp else 0.dp,
                color = Palette.Text,
                shape = RoundedCornerShape(12.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (primary) Color(0xFF04150F) else Palette.Text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun SideRail(current: Screen, onSelect: (Screen) -> Unit) {
    Column(
        modifier = Modifier
            .width(196.dp)
            .fillMaxHeight()
            .padding(start = 18.dp, top = 26.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            "BIZZFY",
            color = Palette.Accent,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp, bottom = 18.dp),
        )
        Screen.values().forEach { screen ->
            RailItem(
                label = screen.label,
                selected = current == screen,
                onClick = { onSelect(screen) },
            )
        }
        Spacer(Modifier.weight(1f))
        Text(
            "Long OK = favourite",
            color = Palette.Muted,
            fontSize = 11.sp,
            modifier = Modifier.padding(start = 16.dp)
        )
    }
}

@Composable
fun KeyValue(label: String, value: String, warn: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            color = Palette.Muted,
            fontSize = 13.sp,
            modifier = Modifier.width(150.dp),
        )
        Text(
            value,
            color = if (warn) Palette.Danger else Palette.Text,
            fontSize = 13.sp,
        )
    }
}

fun initials(name: String): String =
    name.split(' ', '.', '-', '_')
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
