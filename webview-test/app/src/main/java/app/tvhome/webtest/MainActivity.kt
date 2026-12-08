package app.tvhome.webtest

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.graphics.Color

/**
 * Minimal Android TV WebView test. Loads one page, blocks pop-up windows and
 * off-site top-level navigation, supports fullscreen video, and reports what it
 * sees on logcat under the tag "WebTest" (also mirrored in the corner overlay).
 *
 * Change START_URL to test a different page. Nothing here is specific to any
 * one site.
 *
 * Everything the page logs is visible with:
 *   adb logcat -s WebTest
 * and chrome://inspect on the PC can debug the WebView directly (device must
 * be on the same network and showing the "WebView DevTools" entry).
 */
class MainActivity : Activity() {

    companion object {
        private const val TAG = "WebTest"

        // Page to test. Replace the ID to try another title.
        const val START_URL = "https://vidnest.fun/movie/550"

        // Top-level navigations are only allowed to these hosts (and their subdomains).
        private val ALLOWED_HOSTS = listOf("vidnest.fun")

        // A desktop UA gets a normal player layout instead of a mobile page.
        // Delete this line to fall back to the stock Android WebView UA.
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        /**
         * Injected after every page load. It reports media state, every key that
         * reaches the page, and moves focus to the first control when nothing
         * in the page holds focus (the guess that the remote needs).
         */
        private val INJECT_JS = """
            (function () {
              if (window.__webtest) return;
              window.__webtest = true;

              function log(m) { console.log('webtest: ' + m); }

              function describe(el) {
                if (!el) return 'null';
                var d = el.tagName || '?';
                if (el.id) d += '#' + el.id;
                if (el.className && typeof el.className === 'string') d += '.' + el.className.split(' ')[0];
                return d;
              }

              function mediaState() {
                var vs = document.getElementsByTagName('video');
                var out = 'videos=' + vs.length;
                for (var i = 0; i < vs.length; i++) {
                  var v = vs[i];
                  out += ' | v' + i + ' paused=' + v.paused + ' rs=' + v.readyState +
                         ' t=' + (v.currentTime || 0).toFixed(1) + ' dur=' + (v.duration || 0) +
                         ' size=' + v.videoWidth + 'x' + v.videoHeight +
                         ' vol=' + v.volume + ' muted=' + v.muted;
                }
                log('state ' + out);
                return out;
              }
              window.__webtestState = mediaState;

              function firstControl() {
                var sel = 'video, iframe, button, a[href], [tabindex], input, [role=button]';
                var nodes = document.querySelectorAll(sel);
                for (var i = 0; i < nodes.length; i++) {
                  var n = nodes[i];
                  // body/html are the fallback target, never the thing to move focus to.
                  if (n === document.body || n === document.documentElement) continue;
                  if (n.tabIndex < 0) continue;
                  if (n.offsetWidth > 0 && n.offsetHeight > 0) return n;
                }
                return null;
              }

              document.addEventListener('keydown', function (e) {
                var ae = document.activeElement;
                log('key ' + e.key + ' code=' + e.keyCode + ' target=' + describe(e.target) +
                    ' active=' + describe(ae));
                if (!ae || ae === document.body || ae === document.documentElement) {
                  var n = firstControl();
                  if (n) {
                    try { n.focus(); log('auto-focus -> ' + describe(n)); }
                    catch (err) { log('auto-focus failed'); }
                  }
                }
              }, true);

              document.addEventListener('click', function (e) {
                log('click ' + describe(e.target));
              }, true);

              document.addEventListener('playing', function (e) {
                log('playing ' + describe(e.target));
                mediaState();
              }, true);

              document.addEventListener('loadedmetadata', function (e) {
                log('loadedmetadata ' + describe(e.target));
              }, true);

              document.addEventListener('error', function (e) {
                var t = e.target;
                log('error ' + describe(t) + ' src=' + ((t && (t.currentSrc || t.src)) || ''));
                mediaState();
              }, true);

              setTimeout(function () {
                var f = document.querySelector('iframe');
                if (f) {
                  log('iframe src=' + (f.src || '').slice(0, 160));
                  try { f.focus(); log('iframe focus attempted'); }
                  catch (err) { log('iframe focus failed'); }
                } else {
                  log('no iframe on page');
                }
                mediaState();
              }, 3000);

              setInterval(mediaState, 15000);
              log('injected on ' + location.href);
            })();
        """.trimIndent()
    }

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var statusText: TextView

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var blockedNavs = 0
    private var popupAttempts = 0

    // Hosts allowed for top-level navigation; the host of the start URL is added too,
    // so the launcher-style "open this URL" test works for any site.
    private val allowedHosts = ALLOWED_HOSTS.toMutableList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WebView.setWebContentsDebuggingEnabled(true)

        root = FrameLayout(this)
        setContentView(root)

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(0xAA000000.toInt())
            setPadding(18, 10, 18, 10)
            visibility = View.GONE
        }
        root.addView(
            statusText,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { setMargins(0, 24, 24, 0) }
        )

        webView = WebView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.userAgentString = DESKTOP_UA
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url
                    val host = url.host
                    if (host == null || !isAllowed(host)) {
                        blockedNavs++
                        Log.w(TAG, "BLOCKED nav -> $url")
                        note("blocked $blockedNavs -> $host")
                        return true
                    }
                    Log.i(TAG, "allow nav -> $url")
                    note("nav $host")
                    return false
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    Log.i(TAG, "page finished $url")
                    view.evaluateJavascript(INJECT_JS, null)
                }

                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    Log.i(TAG, "page started $url")
                }

                override fun onReceivedError(
                    view: WebView, request: WebResourceRequest, error: WebResourceError
                ) {
                    super.onReceivedError(view, request, error)
                    if (request.isForMainFrame) {
                        Log.e(TAG, "MAIN FRAME ERROR ${error.errorCode} ${error.description} ${request.url}")
                        note("load error ${error.errorCode}")
                    } else {
                        Log.w(TAG, "subresource error ${error.errorCode} ${request.url}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse
                ) {
                    super.onReceivedHttpError(view, request, response)
                    Log.w(TAG, "http ${response.statusCode} ${request.url}")
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message
                ): Boolean {
                    // Refuse all pop-ups.
                    popupAttempts++
                    Log.w(TAG, "POPUP refused (dialog=$isDialog gesture=$isUserGesture) total=$popupAttempts")
                    note("popup $popupAttempts")
                    return false
                }

                override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                    Log.i(TAG, "fullscreen enter")
                    if (customView != null) {
                        callback.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    root.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    this@MainActivity.webView.visibility = View.GONE
                }

                override fun onHideCustomView() {
                    Log.i(TAG, "fullscreen exit")
                    exitFullscreen()
                }

                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    // The site logs heavily; keep only our own lines and real problems.
                    val text = message.message()
                    val level = message.messageLevel()
                    if (text.contains("webtest:") ||
                        level == ConsoleMessage.MessageLevel.ERROR ||
                        level == ConsoleMessage.MessageLevel.WARNING
                    ) {
                        Log.i(TAG, "JS[$level] ${text.take(400)} (${message.sourceId()}:${message.lineNumber()})")
                    }
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    Log.w(TAG, "permission request denied: ${request.resources.joinToString()}")
                    request.deny()
                }
            }
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        webView.loadUrl(startUrl(intent))
        webView.requestFocus()
    }

    /** The page to load: `-d <url>` (or the "url" extra) wins, otherwise START_URL. */
    private fun startUrl(intent: android.content.Intent?): String {
        val requested = intent?.data?.toString() ?: intent?.getStringExtra("url")
        val url = requested?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: START_URL
        requestedUrlHost(url)?.let { host ->
            if (!allowedHosts.contains(host)) {
                allowedHosts.add(host)
                Log.i(TAG, "start url host allowed: $host")
            }
        }
        return url
    }

    private fun requestedUrlHost(url: String): String? = runCatching {
        android.net.Uri.parse(url).host
    }.getOrNull()

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        intent ?: return
        val url = startUrl(intent)
        Log.i(TAG, "new intent -> $url")
        webView.loadUrl(url)
    }

    private fun isAllowed(host: String): Boolean =
        allowedHosts.any { allowed -> host == allowed || host.endsWith(".$allowed") }

    /** Mirror the last event in the corner overlay so it can be read off the TV. */
    private fun note(message: String) {
        Log.i(TAG, "note: $message")
        runOnUiThread {
            statusText.text = "blocked $blockedNavs · popups $popupAttempts\n$message"
            statusText.visibility = View.VISIBLE
        }
    }

    private fun exitFullscreen() {
        customView?.let { root.removeView(it) }
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.visibility = View.VISIBLE
        webView.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Logged so the log shows exactly which keys the remote actually sends.
        Log.d(TAG, "key action=${event.action} code=${event.keyCode} repeat=${event.repeatCount}")
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        when {
            customView != null -> exitFullscreen()
            webView.canGoBack() -> webView.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
