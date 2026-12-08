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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Which text field the on-screen keyboard is editing. */
enum class EditTarget(val title: String) {
    PLAYLIST("Playlist URL (M3U)"),
    EPG("Guide URL (XMLTV)"),
    BROWSER("Web address"),
    TMDB_KEY("TMDB API Key (v3)"),
}

private val letterRows = listOf(
    "qwertyuiop".map { it.toString() },
    "asdfghjkl".map { it.toString() },
    "zxcvbnm".map { it.toString() } + listOf(".", "-", "_"),
    "1234567890".map { it.toString() },
    listOf(":", "/", "?", "=", "&", "%", "#", "@", "+", "~"),
)

private val quickKeys = listOf("https://", "http://", ".m3u", ".xml.gz", ":")

/**
 * A TV keyboard. Compose text fields need a soft keyboard the remote can't drive,
 * so this is a grid of real focusable keys: D-pad to move, OK to type.
 */
@Composable
fun TvKeyboard(
    value: String,
    onValue: (String) -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Surface)
            .border(1.dp, androidx.compose.ui.graphics.Color(0x33FFFFFF), RoundedCornerShape(18.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = value.ifBlank { "Type an address…" },
            color = if (value.isBlank()) Palette.Muted else Palette.Text,
            fontSize = 20.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Palette.Background)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )

        letterRows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { key ->
                    KeyboardKey(key) { onValue(value + key) }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            quickKeys.forEach { key ->
                KeyboardKey(key, width = 108.dp) { onValue(value + key) }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KeyboardKey("SPACE", width = 150.dp) { onValue("$value ") }
            KeyboardKey("DEL", width = 96.dp) {
                if (value.isNotEmpty()) onValue(value.dropLast(1))
            }
            KeyboardKey("CLEAR", width = 110.dp) { onValue("") }
            Spacer(Modifier.weight(1f))
            KeyboardKey("DONE", width = 130.dp, accent = true, onClick = onDone)
            KeyboardKey("CANCEL", width = 130.dp, onClick = onCancel)
        }
    }
}

@Composable
private fun KeyboardKey(
    label: String,
    width: androidx.compose.ui.unit.Dp = 46.dp,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .width(width)
            .height(42.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(
                when {
                    accent -> Palette.Accent
                    focused -> Palette.SurfaceHigh
                    else -> Palette.Background
                }
            )
            .border(
                width = if (focused) 2.dp else 0.dp,
                color = if (focused) Palette.Accent else androidx.compose.ui.graphics.Color.Transparent,
                shape = RoundedCornerShape(9.dp)
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .combinedClickable(onClick = onClick, onLongClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (accent) androidx.compose.ui.graphics.Color(0xFF04150F) else Palette.Text,
            fontSize = if (label.length > 4) 12.sp else 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** Read-only display of a setting; OK opens the keyboard. */
@Composable
fun SettingField(
    label: String,
    value: String,
    empty: String,
    focusedHint: String = "OK to edit",
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Text(label, color = Palette.Muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(Palette.Surface)
                .border(
                    width = if (focused) 2.dp else 1.dp,
                    color = if (focused) Palette.Accent else androidx.compose.ui.graphics.Color(0x22FFFFFF),
                    shape = RoundedCornerShape(11.dp)
                )
                .onFocusChanged { focused = it.isFocused }
                .focusable()
                .combinedClickable(onClick = onClick, onLongClick = onClick)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = value.ifBlank { empty },
                color = if (value.isBlank()) Palette.Muted else Palette.Text,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (focused) {
            Text(focusedHint, color = Palette.Accent, fontSize = 11.sp, modifier = Modifier.padding(top = 3.dp, start = 4.dp))
        }
    }
}
