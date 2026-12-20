package com.tanaka.imageviewer

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import kotlin.math.max

/**
 * アルバムビューア: Web アプリ(assets/www)を WebViewAssetLoader 経由で
 * https://appassets.androidplatform.net/ から読み込むだけの薄いラッパー。
 * ネットワーク権限なし・完全オフライン。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val HOST = "appassets.androidplatform.net"
        const val START_URL = "https://$HOST/assets/www/index.html"
    }

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var insetsController: WindowInsetsControllerCompat
    private var lastInsets: WindowInsetsCompat? = null
    private var immersive = false
    private var webInsets = intArrayOf(0, 0, 0, 0)   // dp: top, bottom, left, right
    lateinit var bridge: AndroidBridge

    // ネイティブ・ピッカー（JSブリッジ AndroidBridge.pickFiles から起動）。結果は bridge.onPicked へ
    private val photoPicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { bridge.onPicked(it) }
    private val openMedia = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { bridge.onPicked(it) }
    private val openZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { bridge.onPicked(listOfNotNull(it)) }

    /** kind: media=フォトピッカー(画像+動画。なければ書類UI) / mediaDoc=書類UI / zip=ZIPファイル */
    fun launchPicker(kind: String) {
        val docTypes = arrayOf("image/*", "video/*")
        runOnUiThread {
            try {
                when (kind) {
                    "zip" -> openZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "multipart/x-zip"))
                    "mediaDoc" -> openMedia.launch(docTypes)
                    else -> {
                        if (ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(this))
                            photoPicker.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                        else openMedia.launch(docTypes)
                    }
                }
            } catch (e: Exception) {
                try {
                    if (kind == "zip") bridge.onPicked(emptyList()) else openMedia.launch(docTypes)
                } catch (e2: Exception) { bridge.onPicked(emptyList()) }
            }
        }
    }

    fun evalJs(js: String, cb: ((String?) -> Unit)? = null) {
        runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(js) { cb?.invoke(it) } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0E1014")) }
        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0E1014"))
            overScrollMode = WebView.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(web)
        setContentView(root)

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // localStorage
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false   // スワイプで動画に切り替えたら自動再生
            setSupportZoom(false)
            builtInZoomControls = false
            textZoom = 100
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                val p = u.path ?: ""
                if (u.host == HOST && (p.startsWith("/media/") || p.startsWith("/thumbs/")))
                    return bridge.repo.serve(p, request.requestHeaders)   // 本体/サムネ（Range 対応）
                return loader.shouldInterceptRequest(u)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != HOST   // 外部サイトへは遷移させない

            override fun onPageFinished(view: WebView, url: String) { pushInsets() }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                runOnUiThread { recreate() }
                return true
            }
        }

        bridge = AndroidBridge(this)
        web.addJavascriptInterface(bridge, "AndroidBridge")

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, ins ->
            lastInsets = ins
            applyInsets()
            WindowInsetsCompat.CONSUMED
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Web アプリ側の戻る処理（シート/ビューア/選択モード/アルバム→一覧）に委譲。何もなければ終了
                web.evaluateJavascript("(function(){return window.__appBack?window.__appBack():false})()") { r ->
                    if (r != "true") finish()
                }
            }
        })

        if (savedInstanceState == null) web.loadUrl(START_URL) else web.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    fun setImmersiveMode(on: Boolean) {
        runOnUiThread {
            immersive = on
            if (on) insetsController.hide(WindowInsetsCompat.Type.systemBars())
            else insetsController.show(WindowInsetsCompat.Type.systemBars())
            applyInsets()
        }
    }

    /** 通常時はルートに余白を付け、没入表示中は余白 0 にして Web 側へ安全領域を CSS 変数で渡す */
    private fun applyInsets() {
        val ins = lastInsets ?: return
        val d = resources.displayMetrics.density
        val cut = ins.getInsets(WindowInsetsCompat.Type.displayCutout())
        if (immersive) {
            val sys = ins.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val ime = ins.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(0, 0, 0, ime.bottom)
            webInsets = intArrayOf(
                (max(sys.top, cut.top) / d).toInt(), (max(sys.bottom, cut.bottom) / d).toInt(),
                (max(sys.left, cut.left) / d).toInt(), (max(sys.right, cut.right) / d).toInt()
            )
        } else {
            val v = ins.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            root.setPadding(v.left, v.top, v.right, v.bottom)
            webInsets = intArrayOf(0, 0, 0, 0)
        }
        pushInsets()
    }

    private fun pushInsets() {
        val a = webInsets
        web.evaluateJavascript(
            "(function(){var r=document.documentElement.style;" +
                "r.setProperty('--sat','${a[0]}px');r.setProperty('--sab','${a[1]}px');" +
                "r.setProperty('--sal','${a[2]}px');r.setProperty('--sar','${a[3]}px');})()", null
        )
    }

    override fun onDestroy() {
        web.removeJavascriptInterface("AndroidBridge")
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }
}
