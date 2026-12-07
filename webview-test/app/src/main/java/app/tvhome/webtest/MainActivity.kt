package app.tvhome.webtest

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * Minimal Android TV WebView test. Loads one page, blocks pop-up windows and
 * off-site top-level navigation, and supports fullscreen video.
 *
 * Change START_URL to test a different page. Nothing here is specific to any
 * one site.
 */
class MainActivity : Activity() {

    companion object {
        // Page to test. Replace the ID to try another title.
        const val START_URL = "https://vidnest.fun/movie/550"

        // Top-level navigations are only allowed to these hosts (and their subdomains).
        private val ALLOWED_HOSTS = listOf("vidnest.fun")
    }

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        root = FrameLayout(this)
        setContentView(root)

        webView = WebView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    // Block top-level navigation away from the allowed hosts (e.g. ad redirects).
                    val host = request.url.host ?: return true
                    return !isAllowed(host)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    // Try to give focus to the player iframe so OK/Enter reaches the play button.
                    view.evaluateJavascript(
                        "(function(){var f=document.querySelector('iframe');if(f){f.focus();}})();",
                        null
                    )
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message
                ): Boolean {
                    // Refuse all pop-ups.
                    return false
                }

                override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                    // Fullscreen video from the page.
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
                    webView.visibility = View.GONE
                }

                override fun onHideCustomView() {
                    exitFullscreen()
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

        webView.loadUrl(START_URL)
        webView.requestFocus()
    }

    private fun isAllowed(host: String): Boolean =
        ALLOWED_HOSTS.any { allowed -> host == allowed || host.endsWith(".$allowed") }

    private fun exitFullscreen() {
        customView?.let { root.removeView(it) }
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.visibility = View.VISIBLE
        webView.requestFocus()
    }

    override fun onBackPressed() {
        when {
            customView != null -> exitFullscreen()
            webView.canGoBack() -> webView.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
