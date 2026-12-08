@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.tvhome.player

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/**
 * A plain browser. You type an address, the page loads, the remote drives it.
 *
 * It deliberately does nothing clever: it does not extract, sniff or hand off any
 * stream URL. If a site plays video in the page, it plays there.
 *
 * Remote mapping:
 *   MENU      address bar
 *   BACK      page back, then exit
 *   OK/whole D-pad  page focus, with arrow keys moving between links when no
 *                   field or player is focused (see the injected script)
 */
class BrowserActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
        private const val TAG = "BizzfyBrowser"

        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        /**
         * D-pad navigation for desktop pages that never expect arrow keys.
         * Arrows move between links/buttons only while nothing is focused, and the
         * event still reaches the page, so players that use arrows for seeking
         * keep working.
         */
        private val DPAD_JS = """
            (function () {
              if (window.__dpadNav) return;
              window.__dpadNav = true;

              function visible(el) {
                if (!el || el.disabled) return false;
                var r = el.getBoundingClientRect();
                if (r.width < 4 || r.height < 4) return false;
                var s = window.getComputedStyle(el);
                return s.visibility !== 'hidden' && s.display !== 'none' && s.opacity !== '0';
              }

              function typing(el) {
                if (!el) return false;
                var t = (el.tagName || '').toUpperCase();
                return t === 'INPUT' || t === 'TEXTAREA' || t === 'SELECT' || el.isContentEditable === true;
              }

              function inPlayer(el) {
                if (!el || !el.closest) return false;
                return !!el.closest('video, [class*="player"], [id*="player"], [class*="video"]');
              }

              function targets() {
                var sel = 'a[href], button, input, select, textarea, [tabindex]:not([tabindex="-1"]), [role="button"]';
                var all = document.querySelectorAll(sel), out = [];
                for (var i = 0; i < all.length; i++) if (visible(all[i])) out.push(all[i]);
                return out;
              }

              var lastFocused = null;
              document.addEventListener('focusin', function (e) { lastFocused = e.target; }, true);

              document.addEventListener('keydown', function (e) {
                if (e.key !== 'ArrowUp' && e.key !== 'ArrowDown' && e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') return;
                var ae = document.activeElement;
                if (typing(ae)) return;
                if (inPlayer(ae)) return;
                if (ae && ae !== document.body && ae !== document.documentElement && !targets().includes(ae)) return;

                var list = targets();
                if (!list.length) return;   // nothing to focus: let the page scroll

                var back = (e.key === 'ArrowLeft' || e.key === 'ArrowUp');
                var i = list.indexOf(ae);
                var next;
                if (i < 0) next = back ? list[list.length - 1] : list[0];
                else next = list[Math.min(list.length - 1, Math.max(0, i + (back ? -1 : 1)))];
                e.preventDefault();
                try { next.focus(); next.scrollIntoView({ block: 'center', inline: 'center' }); } catch (err) {}
                console.log('bizzfy: focus ' + (next.tagName || '?') + ' ' + (next.textContent || '').slice(0, 40));
              }, true);

              console.log('bizzfy: dpad nav ready');
            })();
        """.trimIndent()
    }

    private val overlayOpen = mutableStateOf(false)
    private val typed = mutableStateOf("")
    private val address = mutableStateOf("")
    private val hint = mutableStateOf<String?>(null)
    private val loading = mutableStateOf(false)

    private var webView: WebView? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var root: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WebView.setWebContentsDebuggingEnabled(true)

        val start = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() }
            ?: Prefs(this).browserUrl.takeIf { it.startsWith("http") }
            ?: "https://www.google.com/tv"

        typed.value = start
        address.value = start

        setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        root = FrameLayout(context)
                        val view = buildWebView()
                        webView = view
                        root.addView(
                            view,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                        view.loadUrl(start)
                        view.requestFocus()
                        root
                    }
                )

                val note = hint.value
                if (note != null && !overlayOpen.value) {
                    Text(
                        text = note,
                        color = Color(0xFFD6DBE6),
                        fontSize = 12.sp,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(24.dp)
                            .background(Color(0xAA000000), androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }

                if (overlayOpen.value) {
                    AddressOverlay(
                        value = typed.value,
                        onValue = { typed.value = it },
                        onDone = {
                            val url = typed.value.trim()
                            overlayOpen.value = false
                            if (url.isNotBlank()) open(normalise(url))
                        },
                        onCancel = { overlayOpen.value = false }
                    )
                }
            }
        }

        LaunchedEffectHint()
    }

    private fun LaunchedEffectHint() {
        hint.value = "MENU address · BACK back · hold BACK exit"
        android.os.Handler(mainLooper).postDelayed({
            if (hint.value != null && !overlayOpen.value) hint.value = null
        }, 9000)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(): WebView {
        val view = WebView(this)
        view.setBackgroundColor(0xFF000000.toInt())
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = DESKTOP_UA
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                address.value = request.url.toString()
                return false
            }

            override fun onPageStarted(v: WebView, url: String, favicon: android.graphics.Bitmap?) {
                address.value = url
                loading.value = true
            }

            override fun onPageFinished(v: WebView, url: String) {
                loading.value = false
                address.value = url
                v.evaluateJavascript(DPAD_JS, null)
                Prefs(this@BrowserActivity).browserUrl = url
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                v: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message
            ): Boolean = false

            override fun onShowCustomView(v: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = v
                customViewCallback = callback
                v.setBackgroundColor(0xFF000000.toInt())
                root.addView(
                    v,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                webView?.visibility = View.GONE
                v.requestFocus()
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val text = message.message()
                if (text.contains("bizzfy:") || message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    android.util.Log.i(TAG, "${message.messageLevel()} ${text.take(300)}")
                }
                return true
            }
        }
        return view
    }

    private fun normalise(raw: String): String = when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
        raw.contains(' ') || !raw.contains('.') ->
            "https://www.google.com/search?q=" + android.net.Uri.encode(raw)
        else -> "https://$raw"
    }

    private fun open(url: String) {
        address.value = url
        typed.value = url
        Prefs(this).addBookmark(url)
        webView?.loadUrl(url)
        webView?.requestFocus()
    }

    private fun openAddressBar() {
        typed.value = address.value
        overlayOpen.value = true
        webView?.visibility = View.INVISIBLE
    }

    private fun closeAddressBar() {
        overlayOpen.value = false
        webView?.visibility = View.VISIBLE
        webView?.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_DOWN) {
            if (overlayOpen.value) closeAddressBar() else openAddressBar()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun exitFullscreen() {
        customView?.let { root.removeView(it) }
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView?.visibility = View.VISIBLE
        webView?.requestFocus()
    }

    @Deprecated("TV remotes only send back")
    override fun onBackPressed() {
        when {
            overlayOpen.value -> closeAddressBar()
            customView != null -> exitFullscreen()
            webView?.canGoBack() == true -> webView?.goBack()
            else -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
        }
    }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    override fun onDestroy() {
        webView?.let { view ->
            runCatching { view.stopLoading() }
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            view.destroy()
        }
        webView = null
        super.onDestroy()
    }
}

@Composable
private fun AddressOverlay(
    value: String,
    onValue: (String) -> Unit,
    onDone: () -> Unit,
    onCancel: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(
        modifier = Modifier.fillMaxSize().background(Color(0xF207090D)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.width(880.dp).focusRequester(focus).focusable(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Web address", color = Palette.Accent, fontSize = 20.sp)
            TvKeyboard(value = value, onValue = onValue, onDone = onDone, onCancel = onCancel)
            Text(
                "A word that isn't a site is searched on Google.",
                color = Palette.Muted,
                fontSize = 12.sp,
            )
        }
    }
}
