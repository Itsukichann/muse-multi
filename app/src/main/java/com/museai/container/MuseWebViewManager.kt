package com.museai.container

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.museai.container.ui.MuseAccount
import com.museai.container.ui.MuseUsageQuota
import java.io.File
import java.io.OutputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

data class MuseWebViewError(
    val accountId: String,
    val url: String?,
    val errorCode: Int?,
    val description: String,
    val httpStatusCode: Int? = null,
    val occurredAtEpochMs: Long = System.currentTimeMillis()
)

class MuseWebViewManager {
    private val cachedWebViews = LinkedHashMap<String, WebView>(4, 0.75f, true)
    private var appContext: Context? = null
    private var activeAccountId: String? = null
    private val pendingPaintNudge = mutableSetOf<String>()
    private val pageErrorCallbacks = mutableMapOf<String, (MuseWebViewError?) -> Unit>()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val pendingDownloads = mutableMapOf<String, PendingDownload>()
    private val mainHandler = Handler(Looper.getMainLooper())

    var maxWarmWebViews: Int = DEFAULT_MAX_WARM_WEBVIEWS
        private set

    private val progressCallbacks = mutableMapOf<String, (Int) -> Unit>()
    private val usageCallbacks = mutableMapOf<String, (MuseUsageQuota, Boolean) -> Unit>()
    private val syncFailedCallbacks = mutableMapOf<String, () -> Unit>()
    private val rendererGoneCallbacks = mutableMapOf<String, () -> Unit>()
    private val identityCallbacks = mutableMapOf<String, (String) -> Unit>()
    private val sessionStatusCallbacks = mutableMapOf<String, (String?, String?, Boolean) -> Unit>()
    private val incomingMessageCallbacks = mutableMapOf<String, (String) -> Unit>()
    private val approvalsCallbacks = mutableMapOf<String, (Int) -> Unit>()
    private val scheduledTasksCallbacks = mutableMapOf<String, (List<String>) -> Unit>()

    fun getMaxWarmWebViews(context: Context): Int {
        loadWarmPreference(context)
        return maxWarmWebViews
    }

    fun setMaxWarmWebViews(context: Context, value: Int) {
        appContext = context.applicationContext
        maxWarmWebViews = value.coerceIn(1, 3)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_WARM_WEBVIEWS, maxWarmWebViews)
            .apply()
        trimWarmWebViews(exceptId = activeAccountId)
    }

    fun setMaxWarmWebViews(value: Int) {
        val context = appContext
        if (context != null) {
            setMaxWarmWebViews(context, value)
        } else {
            maxWarmWebViews = value.coerceIn(1, 3)
            trimWarmWebViews(exceptId = activeAccountId)
        }
    }

    fun setPageErrorCallback(
        accountId: String,
        onPageError: ((MuseWebViewError?) -> Unit)?
    ) {
        if (onPageError == null) {
            pageErrorCallbacks.remove(accountId)
        } else {
            pageErrorCallbacks[accountId] = onPageError
        }
    }

    fun retryPage(accountId: String): Boolean {
        val webView = cachedWebViews[accountId] ?: return false
        pageErrorCallbacks[accountId]?.invoke(null)
        webView.post { webView.reload() }
        return true
    }

    private fun loadWarmPreference(context: Context) {
        appContext = context.applicationContext
        maxWarmWebViews = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_WARM_WEBVIEWS, DEFAULT_MAX_WARM_WEBVIEWS)
            .coerceIn(1, 3)
    }

    fun setAccountEventCallbacks(
        accountId: String,
        onIdentityDetected: (String) -> Unit,
        onSessionStatus: (vmState: String?, vmName: String?, expired: Boolean) -> Unit,
        onIncomingMessage: (String) -> Unit,
        onApprovalsUpdated: (Int) -> Unit,
        onScheduledTasksUpdated: (List<String>) -> Unit
    ) {
        identityCallbacks[accountId] = onIdentityDetected
        sessionStatusCallbacks[accountId] = onSessionStatus
        incomingMessageCallbacks[accountId] = onIncomingMessage
        approvalsCallbacks[accountId] = onApprovalsUpdated
        scheduledTasksCallbacks[accountId] = onScheduledTasksUpdated
    }

    fun triggerWebAction(accountId: String, testId: String): Boolean {
        val webView = cachedWebViews[accountId] ?: return false
        val safeId = JSONObject.quote(testId)
        webView.post {
            webView.evaluateJavascript(
                "(function(){var el=document.querySelector('[data-testid='+$safeId+']');if(el){el.click();return true;}return false;})()",
                null
            )
        }
        return true
    }

    val isMultiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    val warmAccountIds: Set<String>
        get() = cachedWebViews.keys.toSet()

    val warmCount: Int
        get() = cachedWebViews.size

    fun accountsWithCookies(accountIds: List<String>): Set<String> {
        if (!isMultiProfileSupported) return emptySet()
        val store = ProfileStore.getInstance()
        return buildSet {
            accountIds.forEach { id ->
                val hasCookie = runCatching {
                    store.getProfile(id)?.cookieManager?.hasCookies() == true
                }.getOrDefault(false)
                if (hasCookie) add(id)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreateWebView(
        context: Context,
        account: MuseAccount,
        onProgressChanged: (Int) -> Unit,
        onUsageCaptured: (MuseUsageQuota, isManual: Boolean) -> Unit,
        onUsageSyncFailed: () -> Unit,
        onRendererGone: () -> Unit,
        onShowFileChooser: (
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: WebChromeClient.FileChooserParams
        ) -> Boolean,
        onPageError: ((MuseWebViewError?) -> Unit)? = null
    ): WebView {
        loadWarmPreference(context)
        activeAccountId = account.id
        progressCallbacks[account.id] = onProgressChanged
        usageCallbacks[account.id] = onUsageCaptured
        syncFailedCallbacks[account.id] = onUsageSyncFailed
        rendererGoneCallbacks[account.id] = onRendererGone
        if (onPageError != null) {
            pageErrorCallbacks[account.id] = onPageError
        }
        pauseOtherWebViews(exceptId = account.id)

        cachedWebViews[account.id]?.let { existing ->
            trimWarmWebViews(exceptId = account.id)
            (existing.parent as? ViewGroup)?.removeView(existing)
            existing.post {
                existing.resumeTimers()
                existing.onResume()
                setObserverActive(existing, true)
                existing.requestLayout()
                existing.invalidate()
                if (existing.url.isNullOrBlank() || existing.url == "about:blank") {
                    existing.loadUrl(account.targetUrl)
                } else {
                    existing.evaluateJavascript("window.__museSyncUsageNow && window.__museSyncUsageNow(false)", null)
                }
            }
            return existing
        }

        trimWarmWebViews(exceptId = account.id, reserveSlotForNew = true)

        if (isMultiProfileSupported) {
            ProfileStore.getInstance().getOrCreateProfile(account.id)
        }

        val webView = WebView(context).apply {
            configureIsolatedProfile(this, account.id)

            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(0xFF060A07.toInt())
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS

            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    val wv = v as? WebView ?: return
                    if (pendingPaintNudge.remove(account.id)) {
                        nudgeWebViewPaint(wv)
                    }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    val wv = v as? WebView ?: return
                    setObserverActive(wv, false)
                    wv.onPause()
                }
            })

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
            }

            addJavascriptInterface(MuseUsageBridge(account.id), "MuseContainerBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: return false
                    if (scheme == "https" || scheme == "http") {
                        return false
                    }
                    if ((scheme == "blob" || scheme == "data") && view != null) {
                        handleDownload(
                            context = context,
                            profileId = account.id,
                            owner = view,
                            url = uri.toString(),
                            userAgent = view.settings.userAgentString.orEmpty(),
                            contentDisposition = "",
                            mimeType = ""
                        )
                        return true
                    }
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                    }
                    return true
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && url != "about:blank") {
                        pageErrorCallbacks[account.id]?.invoke(null)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame != true) return
                    val code = error?.errorCode
                    if (code == WebViewClient.ERROR_ABORTED) return
                    val failingUrl = request.url?.toString()
                    if (failingUrl.isNullOrBlank() || failingUrl == "about:blank") return
                    pageErrorCallbacks[account.id]?.invoke(
                        MuseWebViewError(
                            accountId = account.id,
                            url = failingUrl,
                            errorCode = code,
                            description = error?.description?.toString()?.takeIf { it.isNotBlank() }
                                ?: "Halaman gagal dimuat."
                        )
                    )
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame != true) return
                    val status = errorResponse?.statusCode ?: return
                    if (status < 400) return
                    pageErrorCallbacks[account.id]?.invoke(
                        MuseWebViewError(
                            accountId = account.id,
                            url = request.url?.toString(),
                            errorCode = null,
                            description = "Server menjawab HTTP $status" +
                                (errorResponse.reasonPhrase?.takeIf { it.isNotBlank() }
                                    ?.let { " ($it)" } ?: "") + ".",
                            httpStatusCode = status
                        )
                    )
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view != null && url?.contains("muse.ai", ignoreCase = true) == true) {
                        val observerActive = account.id == activeAccountId
                        view.evaluateJavascript(
                            USAGE_OBSERVER_JS +
                                ";window.__museSetObserverActive && window.__museSetObserverActive($observerActive);",
                            null
                        )
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    val callback = rendererGoneCallbacks[account.id]
                    destroyWebView(account.id, clearCache = false)
                    pendingPaintNudge.add(account.id)
                    callback?.invoke()
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressCallbacks[account.id]?.invoke(newProgress)
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    if (filePathCallback == null || fileChooserParams == null) {
                        return false
                    }
                    return onShowFileChooser(filePathCallback, fileChooserParams)
                }
            }

            val owner = this
            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                handleDownload(
                    context = context,
                    profileId = account.id,
                    owner = owner,
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimeType = mimetype
                )
            }
        }

        cachedWebViews[account.id] = webView
        return webView
    }

    private fun configureIsolatedProfile(webView: WebView, profileId: String) {
        if (isMultiProfileSupported) {
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileId)
            WebViewCompat.setProfile(webView, profileId)
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(webView, true)
        } else {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
        }
    }

    private fun handleDownload(
        context: Context,
        profileId: String,
        owner: WebView,
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String
    ) {
        appContext = context.applicationContext
        val scheme = Uri.parse(url).scheme?.lowercase()
        when (scheme) {
            "blob", "data" -> startInlineDownload(owner, url, contentDisposition, mimeType)
            "https", "http" -> enqueueHttpDownload(
                context, profileId, url, userAgent, contentDisposition, mimeType
            )
            else -> toast("Unduhan gagal: skema ${scheme ?: "tidak dikenal"} tidak didukung.")
        }
    }

    private fun startInlineDownload(
        owner: WebView,
        url: String,
        contentDisposition: String,
        mimeType: String
    ) {
        val downloadId = UUID.randomUUID().toString()
        val suggestedName = suggestedDownloadName(url, contentDisposition, mimeType)
        val script = """
            (function() {
                var url = ${JSONObject.quote(url)};
                var downloadId = ${JSONObject.quote(downloadId)};
                var fileName = ${JSONObject.quote(suggestedName)};
                var mimeType = ${JSONObject.quote(mimeType)};
                var maxBytes = $MAX_INLINE_DOWNLOAD_BYTES;
                function decodeDataUrl(value) {
                    var comma = value.indexOf(',');
                    if (comma === -1) throw new Error('data URL tidak valid');
                    var meta = value.slice(5, comma);
                    var payload = value.slice(comma + 1);
                    var type = meta.split(';')[0] || 'application/octet-stream';
                    var bytes;
                    if (/;base64$/i.test(meta) || meta.indexOf(';base64;') !== -1) {
                        var binary = atob(payload.replace(/\s/g, ''));
                        bytes = new Uint8Array(binary.length);
                        for (var i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
                    } else {
                        bytes = new TextEncoder().encode(decodeURIComponent(payload));
                    }
                    return new Blob([bytes], { type: type });
                }
                async function run() {
                    try {
                        var blob;
                        if (url.indexOf('data:') === 0) {
                            try {
                                blob = await (await fetch(url)).blob();
                            } catch (e) {
                                blob = decodeDataUrl(url);
                            }
                        } else {
                            var response = await fetch(url);
                            if (!response.ok) throw new Error('HTTP ' + response.status);
                            blob = await response.blob();
                        }
                        if (!blob || blob.size === 0) throw new Error('berkas kosong');
                        if (blob.size > maxBytes) {
                            throw new Error('berkas terlalu besar (' +
                                Math.round(blob.size / 1048576) + ' MB)');
                        }
                        var type = mimeType || blob.type || 'application/octet-stream';
                        if (!window.MuseContainerBridge ||
                                !window.MuseContainerBridge.onDownloadStart(
                                    downloadId, fileName, type, blob.size)) {
                            return;
                        }
                        var buffer = new Uint8Array(await blob.arrayBuffer());
                        var chunkSize = 196608;
                        for (var offset = 0; offset < buffer.length; offset += chunkSize) {
                            var part = buffer.subarray(
                                offset, Math.min(offset + chunkSize, buffer.length));
                            var binary = '';
                            for (var i = 0; i < part.length; i += 32768) {
                                binary += String.fromCharCode.apply(null,
                                    part.subarray(i, Math.min(i + 32768, part.length)));
                            }
                            if (!window.MuseContainerBridge.onDownloadChunk(
                                    downloadId, btoa(binary))) {
                                return;
                            }
                        }
                        window.MuseContainerBridge.onDownloadComplete(downloadId);
                    } catch (e) {
                        try {
                            window.MuseContainerBridge.onDownloadFailed(
                                downloadId, String((e && e.message) || e));
                        } catch (ignored) {}
                    }
                }
                run();
            })();
        """.trimIndent()
        owner.post { owner.evaluateJavascript(script, null) }
    }

    private fun enqueueHttpDownload(
        context: Context,
        profileId: String,
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String
    ) {
        runCatching {
            val fileName = uniqueFileName(
                suggestedDownloadName(url, contentDisposition, mimeType),
                mimeType
            )
            val cookie = if (isMultiProfileSupported) {
                runCatching { ProfileStore.getInstance().getProfile(profileId) }
                    .getOrNull()
                    ?.cookieManager
                    ?.getCookie(url)
            } else {
                CookieManager.getInstance().getCookie(url)
            }
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (mimeType.isNotBlank()) setMimeType(mimeType)
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                if (userAgent.isNotBlank()) addRequestHeader("User-Agent", userAgent)
                setTitle(fileName)
                setDescription("Mengunduh dari Muse AI")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: error("DownloadManager tidak tersedia")
            manager.enqueue(request)
            toast("Mengunduh $fileName ke Downloads")
        }.onFailure { error ->
            toast("Unduhan gagal dimulai: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun suggestedDownloadName(
        url: String,
        contentDisposition: String,
        mimeType: String
    ): String {
        val dispositionName = Regex(
            """filename\*?=(?:UTF-8''|")?([^";]+)""",
            RegexOption.IGNORE_CASE
        ).find(contentDisposition)?.groupValues?.getOrNull(1)?.trim()?.trim('"')
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.takeIf { it.isNotBlank() }
        if (dispositionName != null) return dispositionName
        val scheme = Uri.parse(url).scheme?.lowercase()
        if (scheme == "https" || scheme == "http") {
            return URLUtil.guessFileName(url, contentDisposition, mimeType)
        }
        return "muse-download"
    }

    private fun uniqueFileName(rawName: String, mimeType: String?): String {
        val cleaned = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001F<>:\"\/\\\\|?*]"), "_")
            .trim()
            .ifBlank { "muse-download" }
        val dot = cleaned.lastIndexOf('.')
        val base = if (dot > 0) cleaned.substring(0, dot) else cleaned
        val extension = if (dot > 0) cleaned.substring(dot) else extensionForMime(mimeType)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        return "${base}_$stamp$extension"
    }

    private fun extensionForMime(mimeType: String?): String =
        when (mimeType?.substringBefore(';')?.trim()?.lowercase()) {
            "image/png" -> ".png"
            "image/jpeg" -> ".jpg"
            "image/gif" -> ".gif"
            "image/webp" -> ".webp"
            "application/pdf" -> ".pdf"
            "application/zip" -> ".zip"
            "application/json" -> ".json"
            "text/plain" -> ".txt"
            "text/html" -> ".html"
            "text/csv" -> ".csv"
            "text/markdown" -> ".md"
            "audio/mpeg" -> ".mp3"
            "audio/wav", "audio/x-wav" -> ".wav"
            "video/mp4" -> ".mp4"
            else -> ".bin"
        }

    private class PendingDownload(
        val accountId: String,
        val fileName: String,
        val mimeType: String,
        val uri: Uri?,
        val file: File?,
        val output: OutputStream,
        var bytesWritten: Long = 0L
    )

    private fun openPendingDownload(
        accountId: String,
        downloadId: String,
        suggestedName: String,
        mimeType: String,
        expectedBytes: Long
    ): Boolean {
        val context = appContext ?: return false
        val cleanMime = mimeType.substringBefore(';').trim()
            .ifBlank { "application/octet-stream" }
        val fileName = uniqueFileName(suggestedName, cleanMime)
        var createdUri: Uri? = null
        var createdFile: File? = null
        return runCatching {
            if (expectedBytes > MAX_INLINE_DOWNLOAD_BYTES) {
                error("berkas terlalu besar (${expectedBytes / 1048576} MB)")
            }
            val pending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, cleanMime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore menolak membuat berkas di Downloads")
                createdUri = uri
                val output = resolver.openOutputStream(uri)
                    ?: error("tidak bisa membuka berkas tujuan di Downloads")
                PendingDownload(accountId, fileName, cleanMime, uri, null, output)
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: context.filesDir
                dir.mkdirs()
                val file = File(dir, fileName)
                createdFile = file
                PendingDownload(accountId, fileName, cleanMime, null, file, file.outputStream())
            }
            synchronized(pendingDownloads) { pendingDownloads[downloadId] = pending }
            toast("Mengunduh $fileName ke Downloads")
            true
        }.getOrElse { error ->
            if (createdUri != null) {
                runCatching { context.contentResolver.delete(createdUri, null, null) }
            }
            if (createdFile != null) {
                runCatching { createdFile.delete() }
            }
            toast("Unduhan gagal: ${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun writeDownloadChunk(downloadId: String, base64Chunk: String): Boolean {
        val pending = synchronized(pendingDownloads) { pendingDownloads[downloadId] }
            ?: return false
        return runCatching {
            val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
            if (pending.bytesWritten + bytes.size > MAX_INLINE_DOWNLOAD_BYTES) {
                error("berkas melebihi batas ${MAX_INLINE_DOWNLOAD_BYTES / 1048576} MB")
            }
            pending.output.write(bytes)
            pending.bytesWritten += bytes.size
            true
        }.getOrElse { error ->
            failPendingDownload(downloadId, error.message ?: error.javaClass.simpleName)
            false
        }
    }

    private fun completePendingDownload(downloadId: String) {
        val pending = synchronized(pendingDownloads) { pendingDownloads.remove(downloadId) }
            ?: return
        runCatching {
            pending.output.flush()
            pending.output.close()
            val context = appContext ?: error("konteks aplikasi tidak tersedia")
            if (pending.uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                if (context.contentResolver.update(pending.uri, values, null, null) == 0) {
                    error("MediaStore gagal menyelesaikan berkas")
                }
            }
            val location = if (pending.file != null) {
                "folder Downloads aplikasi"
            } else {
                "Downloads"
            }
            toast("Unduhan selesai: ${pending.fileName} ($location)")
        }.onFailure { error ->
            deletePendingDownload(pending)
            toast("Unduhan gagal: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun failPendingDownload(downloadId: String, reason: String) {
        val pending = synchronized(pendingDownloads) { pendingDownloads.remove(downloadId) }
        if (pending != null) deletePendingDownload(pending)
        toast("Unduhan gagal: ${reason.ifBlank { "sebab tidak diketahui" }}")
    }

    private fun deletePendingDownload(pending: PendingDownload) {
        runCatching { pending.output.close() }
        val context = appContext
        if (pending.uri != null && context != null) {
            runCatching { context.contentResolver.delete(pending.uri, null, null) }
        }
        if (pending.file != null) {
            runCatching { pending.file.delete() }
        }
    }

    private fun toast(message: String) {
        val context = appContext ?: return
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    fun pauseOtherWebViews(exceptId: String? = null) {
        cachedWebViews.forEach { (id, webView) ->
            if (id != exceptId) {
                pauseWebView(webView)
            }
        }
    }

    fun pauseAllWebViews() {
        pauseOtherWebViews(exceptId = null)
    }

    fun pauseWebView(accountId: String) {
        cachedWebViews[accountId]?.let { pauseWebView(it) }
    }

    fun pauseWebView(webView: WebView) {
        setObserverActive(webView, false)
        runCatching { webView.onPause() }
    }

    fun resumeActiveWebView(accountId: String) {
        val webView = cachedWebViews[accountId] ?: return
        activeAccountId = accountId
        runCatching {
            webView.resumeTimers()
            webView.onResume()
            setObserverActive(webView, true)
            if (pendingPaintNudge.remove(accountId)) {
                nudgeWebViewPaint(webView)
            }
        }
    }

    fun setObserverActive(accountId: String, active: Boolean) {
        cachedWebViews[accountId]?.let { setObserverActive(it, active) }
    }

    private fun setObserverActive(webView: WebView, active: Boolean) {
        runCatching {
            webView.evaluateJavascript(
                "window.__museSetObserverActive && window.__museSetObserverActive($active)",
                null
            )
        }
    }

    private fun nudgeWebViewPaint(webView: WebView) {
        webView.resumeTimers()
        webView.onResume()
        webView.post {
            webView.requestLayout()
            webView.invalidate()
            webView.evaluateJavascript(
                "(function(){try{requestAnimationFrame(function(){if(document.documentElement){document.documentElement.style.opacity='0.999';requestAnimationFrame(function(){document.documentElement.style.opacity='';});}});}catch(e){}})()",
                null
            )
        }
    }

    private fun trimWarmWebViews(
        exceptId: String?,
        reserveSlotForNew: Boolean = false
    ) {
        val limit = if (reserveSlotForNew) {
            (maxWarmWebViews - 1).coerceAtLeast(0)
        } else {
            maxWarmWebViews
        }
        while (cachedWebViews.size > limit) {
            val victim = cachedWebViews.keys.firstOrNull { it != exceptId } ?: break
            destroyWebView(victim, clearCache = false)
        }
    }

    fun flushAllCookies() {
        if (isMultiProfileSupported) {
            cachedWebViews.keys.forEach { id -> flushCookies(id) }
        } else {
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    private fun flushCookies(profileId: String) {
        if (isMultiProfileSupported) {
            runCatching {
                ProfileStore.getInstance().getProfile(profileId)?.cookieManager?.flush()
            }
        } else {
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    fun destroyWebView(profileId: String, clearCache: Boolean = true) {
        progressCallbacks.remove(profileId)
        usageCallbacks.remove(profileId)
        syncFailedCallbacks.remove(profileId)
        rendererGoneCallbacks.remove(profileId)
        identityCallbacks.remove(profileId)
        sessionStatusCallbacks.remove(profileId)
        incomingMessageCallbacks.remove(profileId)
        approvalsCallbacks.remove(profileId)
        scheduledTasksCallbacks.remove(profileId)
        pageErrorCallbacks.remove(profileId)
        if (activeAccountId == profileId) {
            activeAccountId = null
        }
        val webView = cachedWebViews.remove(profileId) ?: return
        downloadExecutor.execute {
            val orphaned = synchronized(pendingDownloads) {
                pendingDownloads.entries
                    .filter { it.value.accountId == profileId }
                    .map { it.key }
            }
            orphaned.forEach {
                failPendingDownload(it, "akun ditutup sebelum unduhan selesai")
            }
        }
        flushCookies(profileId)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.clearHistory()
        if (clearCache) {
            webView.clearCache(true)
        }
        webView.removeAllViews()
        webView.destroy()
    }

    fun resetOrDeleteProfile(profileId: String) {
        destroyWebView(profileId, clearCache = true)

        if (isMultiProfileSupported) {
            val profileStore = ProfileStore.getInstance()
            val profile = runCatching { profileStore.getProfile(profileId) }.getOrNull()
            if (profile != null) {
                profile.cookieManager.removeAllCookies(null)
                profile.cookieManager.flush()
                profile.webStorage.deleteAllData()
                runCatching { profileStore.deleteProfile(profileId) }
            }
        } else {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()
            WebStorage.getInstance().deleteAllData()
        }
    }

    fun destroyAll() {
        val keys = cachedWebViews.keys.toList()
        keys.forEach { destroyWebView(it, clearCache = false) }
    }

    fun scanUsageNow(webView: WebView) {
        webView.evaluateJavascript(USAGE_OBSERVER_JS) {
            webView.evaluateJavascript(
                "window.__museSetObserverActive && window.__museSetObserverActive(true);" +
                    "window.__museSyncUsageNow && window.__museSyncUsageNow(true)",
                null
            )
        }
    }

    private inner class MuseUsageBridge(
        private val accountId: String
    ) {
        @JavascriptInterface
        fun onUsageParsed(jsonPayload: String, isManual: Boolean) {
            val parsed = runCatching {
                val obj = JSONObject(jsonPayload)
                MuseUsageQuota(
                    planName = obj.optString("planName", "").trim(),
                    weeklyUsedPercent = if (obj.has("weeklyUsedPercent") && !obj.isNull("weeklyUsedPercent")) {
                        obj.optInt("weeklyUsedPercent").coerceIn(0, 100)
                    } else {
                        null
                    },
                    weeklyResetText = obj.optString("weeklyResetText", "").trim(),
                    additionalUsedPercent = if (obj.has("additionalUsedPercent") && !obj.isNull("additionalUsedPercent")) {
                        obj.optInt("additionalUsedPercent").coerceIn(0, 100)
                    } else {
                        null
                    },
                    additionalLeftText = obj.optString("additionalLeftText", "").trim(),
                    additionalPermanent = obj.optBoolean("additionalPermanent", false),
                    syncedAtEpochMs = System.currentTimeMillis()
                )
            }.getOrNull() ?: return

            if (parsed.weeklyUsedPercent == null && parsed.additionalUsedPercent == null) return

            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post {
                    usageCallbacks[accountId]?.invoke(parsed, isManual)
                }
            } else {
                usageCallbacks[accountId]?.invoke(parsed, isManual)
            }
        }

        @JavascriptInterface
        fun onSyncFailed() {
            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post {
                    syncFailedCallbacks[accountId]?.invoke()
                }
            } else {
                syncFailedCallbacks[accountId]?.invoke()
            }
        }

        @JavascriptInterface
        fun onIdentityDetected(name: String) {
            val clean = name.trim()
            if (clean.isEmpty()) return
            postToWebView { identityCallbacks[accountId]?.invoke(clean) }
        }

        @JavascriptInterface
        fun onSessionStatus(vmState: String?, vmName: String?, expired: Boolean) {
            val cleanState = vmState?.trim()?.takeIf { it.isNotEmpty() }
            val cleanName = vmName?.trim()?.takeIf { it.isNotEmpty() }
            postToWebView { sessionStatusCallbacks[accountId]?.invoke(cleanState, cleanName, expired) }
        }

        @JavascriptInterface
        fun onIncomingMessage(preview: String) {
            val clean = preview.trim()
            postToWebView { incomingMessageCallbacks[accountId]?.invoke(clean) }
        }

        @JavascriptInterface
        fun onApprovalsUpdated(count: Int) {
            postToWebView { approvalsCallbacks[accountId]?.invoke(count.coerceAtLeast(0)) }
        }

        @JavascriptInterface
        fun onScheduledTasksUpdated(tasksJson: String) {
            val list = runCatching {
                val arr = org.json.JSONArray(tasksJson)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "").trim()
                        if (item.isNotEmpty()) add(item)
                    }
                }
            }.getOrDefault(emptyList())
            postToWebView { scheduledTasksCallbacks[accountId]?.invoke(list) }
        }

        @JavascriptInterface
        fun onDownloadStart(
            downloadId: String,
            fileName: String,
            mimeType: String,
            expectedBytes: Long
        ): Boolean = openPendingDownload(accountId, downloadId, fileName, mimeType, expectedBytes)

        @JavascriptInterface
        fun onDownloadChunk(downloadId: String, base64Chunk: String): Boolean {
            val future = downloadExecutor.submit<Boolean> {
                writeDownloadChunk(downloadId, base64Chunk)
            }
            return runCatching { future.get() }.getOrDefault(false)
        }

        @JavascriptInterface
        fun onDownloadComplete(downloadId: String) {
            downloadExecutor.execute { completePendingDownload(downloadId) }
        }

        @JavascriptInterface
        fun onDownloadFailed(downloadId: String, reason: String) {
            downloadExecutor.execute { failPendingDownload(downloadId, reason) }
        }

        private fun postToWebView(block: () -> Unit) {
            val webView = cachedWebViews[accountId]
            if (webView != null) {
                webView.post(block)
            } else {
                block()
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "muse_webview_prefs"
        private const val KEY_WARM_WEBVIEWS = "warm_webviews"
        private const val DEFAULT_MAX_WARM_WEBVIEWS = 1
        private const val MAX_INLINE_DOWNLOAD_BYTES = 128L * 1024L * 1024L
        private val USAGE_OBSERVER_JS = """
            (function() {
              if (!location.hostname || location.hostname.indexOf('muse.ai') === -1) return;

              var FALLBACK_SUB_ACTION_ID = '406cd44441421b58cea8309747129141947de9f499';

              function parseSubscriptionObject(sub) {
                if (!sub || typeof sub !== 'object') return null;
                var usage = sub.usage || {};
                var weeklyPct = typeof usage.percentUsed === 'number' ? Math.round(usage.percentUsed) : null;
                if (weeklyPct === null && typeof sub.usageRowValueLabel === 'string') {
                  var wm = sub.usageRowValueLabel.match(/(\d{1,3})\s*%/);
                  if (wm) weeklyPct = parseInt(wm[1], 10);
                }

                var resetText = '';
                if (typeof sub.statusSubtitle === 'string' && sub.statusSubtitle.trim()) {
                  resetText = sub.statusSubtitle
                    .replace(/^weekly\s+limit\s+resets?(?:\s+on)?\s+/i, '')
                    .replace(/^resets?(?:\s+on)?\s+/i, '')
                    .trim();
                } else if (typeof usage.resetsAt === 'number' && usage.resetsAt > 0) {
                  try {
                    var d = new Date(usage.resetsAt * 1000);
                    resetText = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });
                  } catch (e) {}
                }

                var planName = '';
                if (typeof sub.usageRowLabel === 'string' && sub.usageRowLabel.trim()) {
                  planName = sub.usageRowLabel.trim();
                } else if (sub.tier && typeof sub.tier.name === 'string') {
                  planName = sub.tier.name.trim();
                }

                var addPct = null;
                var addLeft = '';
                if (typeof sub.topupRowValueLabel === 'string' && sub.topupRowValueLabel.trim()) {
                  var am = sub.topupRowValueLabel.match(/(\d{1,3})\s*%\s*used(?:\s*\(([^)]+)\))?/i);
                  if (am) {
                    addPct = parseInt(am[1], 10);
                    if (am[2]) addLeft = am[2].trim();
                  } else {
                    addLeft = sub.topupRowValueLabel.trim();
                  }
                }
                if (addPct === null && typeof sub.topupTotal === 'number' && sub.topupTotal > 0 && typeof sub.topupBalance === 'number') {
                  addPct = Math.max(0, Math.min(100, Math.round((1 - (sub.topupBalance / sub.topupTotal)) * 100)));
                }
                var addPermanent = !!(
                  (typeof sub.topupTotal === 'number' && sub.topupTotal > 0) ||
                  (typeof sub.topupBalance === 'number' && sub.topupBalance > 0) ||
                  (typeof sub.topupRowLabel === 'string' && sub.topupRowLabel.trim())
                );

                if (weeklyPct === null && addPct === null) return null;
                return {
                  planName: planName,
                  weeklyUsedPercent: weeklyPct,
                  weeklyResetText: resetText,
                  additionalUsedPercent: addPct,
                  additionalLeftText: addLeft,
                  additionalPermanent: addPermanent
                };
              }

              function parseRscText(text) {
                if (!text || text.indexOf('"subscription"') === -1) return null;
                var lines = text.split(/\r?\n/);
                for (var i = 0; i < lines.length; i++) {
                  var line = lines[i].trim();
                  var colonIdx = line.indexOf(':');
                  var jsonPart = colonIdx > 0 && colonIdx <= 4 ? line.slice(colonIdx + 1) : line;
                  if (jsonPart.charAt(0) !== '{') continue;
                  try {
                    var parsed = JSON.parse(jsonPart);
                    if (parsed && parsed.subscription) {
                      return parseSubscriptionObject(parsed.subscription);
                    }
                  } catch (e) {}
                }
                return null;
              }

              function extractDomUsage() {
                var roots = [];
                var panel = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"]');
                if (panel) roots.push(panel);
                var dialog = document.querySelector('[role="dialog"]');
                if (dialog && roots.indexOf(dialog) === -1) roots.push(dialog);
                var main = document.querySelector('main');
                if (main && roots.indexOf(main) === -1) roots.push(main);
                var root = null;
                for (var r = 0; r < roots.length; r++) {
                  var rootText = roots[r].textContent || '';
                  if (rootText.indexOf('% used') !== -1 || rootText.indexOf('Weekly limit') !== -1) {
                    root = roots[r];
                    break;
                  }
                }
                if (!root) {
                  if (!document.body) return null;
                  var bodyText = document.body.textContent || '';
                  if (bodyText.indexOf('% used') === -1 && bodyText.indexOf('Weekly limit') === -1) {
                    return null;
                  }
                  root = document.body;
                }
                var rawText = root.innerText || '';
                if (!rawText || (rawText.indexOf('% used') === -1 && rawText.indexOf('Weekly limit') === -1)) {
                  return null;
                }

                var lines = rawText.split(/\r?\n/).map(function(s) { return s.trim(); }).filter(Boolean);
                var usageIdx = -1;
                for (var i = 0; i < lines.length; i++) {
                  if (/^usage$/i.test(lines[i])) {
                    usageIdx = i;
                    break;
                  }
                }

                var slice = usageIdx >= 0 ? lines.slice(usageIdx + 1, usageIdx + 24) : lines;
                var endIdx = slice.length;
                for (var j = 0; j < slice.length; j++) {
                  if (/^(language|appearance|meta account|redeem invite code)$/i.test(slice[j])) {
                    endIdx = j;
                    break;
                  }
                }
                var block = slice.slice(0, endIdx);
                var addIdx = -1;
                for (var k = 0; k < block.length; k++) {
                  if (/additional\s+tokens/i.test(block[k])) {
                    addIdx = k;
                    break;
                  }
                }

                var weeklyLines = addIdx >= 0 ? block.slice(0, addIdx) : block;
                var addLines = addIdx >= 0 ? block.slice(addIdx) : [];

                var weeklyText = weeklyLines.join('\n');
                var addText = addLines.join('\n');

                var weeklyPctMatch = weeklyText.match(/(\d{1,3})\s*%\s*used/i);
                var weeklyResetMatch = weeklyText.match(/weekly\s+limit\s+resets?(?:\s+on)?\s+([^\n]+)/i);
                var planName = '';
                for (var p = 0; p < weeklyLines.length; p++) {
                  var line = weeklyLines[p];
                  if (/%|\bweekly\b|\bupgrade\b|\bnever expires\b/i.test(line)) continue;
                  if (line.length >= 2 && line.length <= 36) {
                    planName = line;
                    break;
                  }
                }

                var addPctMatch = addText.match(/(\d{1,3})\s*%\s*used(?:\s*\(([^)]+)\))?/i);
                var addLeftMatch = addText.match(/\(([^)]*(?:left|tokens)[^)]*)\)/i);
                var addPermanent = /never\s+expires/i.test(addText);

                var weeklyPct = weeklyPctMatch ? parseInt(weeklyPctMatch[1], 10) : null;
                var addPct = addPctMatch ? parseInt(addPctMatch[1], 10) : null;
                if (weeklyPct === null && addPct === null) return null;

                return {
                  planName: planName,
                  weeklyUsedPercent: weeklyPct,
                  weeklyResetText: weeklyResetMatch ? weeklyResetMatch[1].trim() : '',
                  additionalUsedPercent: addPct,
                  additionalLeftText: addPctMatch && addPctMatch[2]
                    ? addPctMatch[2].trim()
                    : (addLeftMatch ? addLeftMatch[1].trim() : ''),
                  additionalPermanent: addPermanent
                };
              }

              function emitQuota(parsed, isManual) {
                if (!parsed) return false;
                var key = JSON.stringify(parsed);
                if (isManual || window.__museLastUsagePayload !== key) {
                  window.__museLastUsagePayload = key;
                  if (window.MuseContainerBridge && window.MuseContainerBridge.onUsageParsed) {
                    window.MuseContainerBridge.onUsageParsed(key, !!isManual);
                  }
                }
                return true;
              }

              async function resolveSubscriptionActionId() {
                if (window.__museSubActionId) return window.__museSubActionId;
                try {
                  var scripts = document.querySelectorAll('script[src*="/_next/static/"]');
                  for (var i = 0; i < scripts.length; i++) {
                    var src = scripts[i].src;
                    if (!src) continue;
                    try {
                      var res = await window.__museRawFetch(src, { cache: 'force-cache' });
                      var txt = await res.text();
                      var m = txt.match(/["']([0-9a-f]{40,42})["'][^;\n]{0,120}"fetchSubscriptionAction"/);
                      if (m && m[1]) {
                        window.__museSubActionId = m[1];
                        return m[1];
                      }
                    } catch (e) {}
                  }
                } catch (e) {}
                return FALLBACK_SUB_ACTION_ID;
              }

              async function fetchQuotaDirect(isManual) {
                if (window.__museQuotaFetching) return false;
                window.__museQuotaFetching = true;
                try {
                  var actionId = await resolveSubscriptionActionId();
                  var res = await window.__museRawFetch('/', {
                    method: 'POST',
                    credentials: 'include',
                    headers: {
                      'Accept': 'text/x-component',
                      'Content-Type': 'text/plain;charset=UTF-8',
                      'Next-Action': actionId
                    },
                    body: JSON.stringify([{ includeAgreement: false }])
                  });
                  if (res && res.ok) {
                    var txt = await res.text();
                    var parsed = parseRscText(txt);
                    if (parsed) {
                      return emitQuota(parsed, isManual);
                    }
                  }
                } catch (e) {
                } finally {
                  window.__museQuotaFetching = false;
                }
                return false;
              }

              window.__museSyncUsageNow = async function(isManual) {
                var ok = await fetchQuotaDirect(isManual);
                if (!ok) {
                  var domParsed = extractDomUsage();
                  ok = emitQuota(domParsed, isManual);
                }
                if (!ok && isManual && window.MuseContainerBridge && window.MuseContainerBridge.onSyncFailed) {
                  window.MuseContainerBridge.onSyncFailed();
                }
                return ok;
              };

              if (window.__museObserverActive === undefined) {
                window.__museObserverActive = true;
              }

              if (!window.__museRawFetch) {
                window.__museRawFetch = window.fetch.bind(window);
                window.fetch = async function() {
                  var input = arguments[0];
                  var init = arguments[1] || {};
                  var res = await window.__museRawFetch.apply(window, arguments);
                  try {
                    handleFetchResponse(input, init, res);
                  } catch (e) {}
                  return res;
                };
              }

              function headerValue(headers, name) {
                try {
                  if (!headers) return '';
                  if (typeof headers.get === 'function') return headers.get(name) || '';
                  if (Array.isArray(headers)) {
                    for (var i = 0; i < headers.length; i++) {
                      var pair = headers[i];
                      if (pair && String(pair[0] || '').toLowerCase() === name) {
                        return String(pair[1] || '');
                      }
                    }
                    return '';
                  }
                  for (var key in headers) {
                    if (key.toLowerCase() === name) return String(headers[key] || '');
                  }
                } catch (e) {}
                return '';
              }

              function emitSessionStatus(state, name, expired) {
                if (window.MuseContainerBridge && window.MuseContainerBridge.onSessionStatus) {
                  window.MuseContainerBridge.onSessionStatus(state || '', name || '', !!expired);
                }
              }

              function handleFetchResponse(input, init, res) {
                var url = typeof input === 'string' ? input : (input && input.url) || String(input || '');
                if (!url) return;
                var path = url;
                try {
                  path = new URL(url, location.href).pathname;
                } catch (e) {}
                if (path.indexOf('/api/session') !== -1) {
                  res.clone().json().then(function(data) {
                    emitSessionStatus(
                      data && (data.vm_state || data.status)
                        ? String(data.vm_state || data.status) : '',
                      data && data.vm_name ? String(data.vm_name) : '',
                      res.status === 401
                    );
                  }).catch(function() {
                    if (res.status === 401) emitSessionStatus('', '', true);
                  });
                  return;
                }
                if (res.status === 401 && path.indexOf('/api/') === 0) {
                  emitSessionStatus('', '', true);
                }
                var actionId = headerValue(init.headers, 'next-action') ||
                  headerValue(input && input.headers, 'next-action');
                var isSubscriptionAction = !!actionId && (
                  actionId === window.__museSubActionId ||
                  actionId === FALLBACK_SUB_ACTION_ID
                );
                var isUsageEndpoint = /\/(subscription|usage)(\/|$)/i.test(path);
                if (isSubscriptionAction || isUsageEndpoint) {
                  var contentType = '';
                  try {
                    contentType = res.headers.get('content-type') || '';
                  } catch (e) {}
                  if (contentType.indexOf('application/json') !== -1) {
                    res.clone().json().then(function(data) {
                      var parsed = parseSubscriptionObject(
                        data && data.subscription ? data.subscription : data);
                      if (parsed) emitQuota(parsed, false);
                    }).catch(function() {});
                  } else {
                    res.clone().text().then(function(text) {
                      var parsed = parseRscText(text);
                      if (parsed) emitQuota(parsed, false);
                    }).catch(function() {});
                  }
                  return;
                }
                if (res.ok && window.__museObserverActive &&
                    /\/api\/hatch\/.*(chat|message|run|agent|stream)/i.test(path)) {
                  if (window.__musePostChatTimer) clearTimeout(window.__musePostChatTimer);
                  window.__musePostChatTimer = setTimeout(function() {
                    if (window.__museObserverActive) window.__museSyncUsageNow(false);
                  }, 2200);
                }
              }

              if (!window.__museObserverInstalled) {
                window.__museObserverInstalled = true;
                window.__musePageSettled = false;
                window.__museLastAssistantCount = 0;
                window.__museLastIdentity = '';
                window.__museLastApprovals = -1;
                window.__museLastTasksJson = '';
                window.__museObservedPanel = null;
                window.__museObservedMain = null;
                var observerTimer = null;

                function detectIdentity() {
                  try {
                    var title = document.title || '';
                    var match = title.match(/Chat\s*[—\-]\s*(.+)$/i);
                    var name = match && match[1] ? match[1].trim() : '';
                    if (!name) {
                      var idEl = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"] [data-testid*="identity"], header [data-testid*="user"]');
                      if (idEl && idEl.textContent) name = idEl.textContent.trim().split('\n')[0].trim();
                    }
                    if (name && name !== window.__museLastIdentity && window.MuseContainerBridge && window.MuseContainerBridge.onIdentityDetected) {
                      window.__museLastIdentity = name;
                      window.MuseContainerBridge.onIdentityDetected(name);
                    }
                  } catch (e) {}
                }

                function detectPanelState() {
                  try {
                    var panel = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"]');
                    if (!panel) return;
                    var text = panel.innerText || '';
                    var apprMatch = text.match(/Approvals?\s*\(?(\d+)\)?/i);
                    var apprCount = apprMatch ? parseInt(apprMatch[1], 10) : 0;
                    if (apprCount !== window.__museLastApprovals && window.MuseContainerBridge && window.MuseContainerBridge.onApprovalsUpdated) {
                      window.__museLastApprovals = apprCount;
                      window.MuseContainerBridge.onApprovalsUpdated(apprCount);
                    }
                    var tasks = [];
                    var headings = panel.querySelectorAll('h3');
                    for (var i = 0; i < headings.length; i++) {
                      var headingText = (headings[i].textContent || '').trim();
                      if (/scheduled tasks?/i.test(headingText)) {
                        tasks.push(headingText);
                        var nextEl = headings[i].nextElementSibling;
                        if (nextEl) {
                          var items = nextEl.querySelectorAll('li, [role="listitem"], p');
                          for (var j = 0; j < items.length && tasks.length < 6; j++) {
                            var itemText = (items[j].textContent || '').trim();
                            if (itemText) tasks.push(itemText);
                          }
                        }
                      }
                    }
                    var tasksJson = JSON.stringify(tasks);
                    if (tasksJson !== window.__museLastTasksJson && window.MuseContainerBridge && window.MuseContainerBridge.onScheduledTasksUpdated) {
                      window.__museLastTasksJson = tasksJson;
                      window.MuseContainerBridge.onScheduledTasksUpdated(tasksJson);
                    }
                  } catch (e) {}
                }

                function assistantMessages() {
                  var scope = document.querySelector('main') || document;
                  return scope.querySelectorAll('[aria-label*="Assistant message" i], [data-testid*="assistant-message" i]');
                }

                function detectIncomingAssistant() {
                  try {
                    var msgs = assistantMessages();
                    var count = msgs.length;
                    if (!window.__musePageSettled) {
                      window.__museLastAssistantCount = count;
                      return;
                    }
                    if (count > window.__museLastAssistantCount) {
                      window.__museLastAssistantCount = count;
                      var last = msgs[count - 1];
                      var preview = last && last.innerText ? last.innerText.trim().slice(0, 140) : 'Pesan baru dari Muse';
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onIncomingMessage) {
                        window.MuseContainerBridge.onIncomingMessage(preview);
                      }
                    }
                  } catch (e) {}
                }

                if (window.Notification && !window.__museNotifHooked) {
                  window.__museNotifHooked = true;
                  var OrigNotif = window.Notification;
                  window.Notification = function(title, opts) {
                    try {
                      var body = (opts && opts.body) ? String(opts.body) : String(title || '');
                      if (window.MuseContainerBridge && window.MuseContainerBridge.onIncomingMessage) {
                        window.MuseContainerBridge.onIncomingMessage(body.slice(0, 140));
                      }
                    } catch (e) {}
                    return new OrigNotif(title, opts);
                  };
                  window.Notification.permission = OrigNotif.permission;
                  window.Notification.requestPermission = OrigNotif.requestPermission ? OrigNotif.requestPermission.bind(OrigNotif) : undefined;
                }

                function runObserverWork() {
                  if (!window.__museObserverActive) return;
                  bindObserverTargets();
                  detectIdentity();
                  detectPanelState();
                  detectIncomingAssistant();
                  var domParsed = extractDomUsage();
                  if (domParsed) emitQuota(domParsed, false);
                }

                function scheduleObserverWork() {
                  if (!window.__museObserverActive) return;
                  if (observerTimer) clearTimeout(observerTimer);
                  observerTimer = setTimeout(runObserverWork, 1500);
                }

                var observer = new MutationObserver(scheduleObserverWork);
                window.__museObserver = observer;

                function bindObserverTargets() {
                  if (!window.__museObserverActive) return;
                  var main = document.querySelector('main');
                  if (main && main !== window.__museObservedMain) {
                    window.__museObservedMain = main;
                    observer.observe(main, { childList: true, subtree: true });
                  }
                  var panel = document.querySelector('[data-testid="hatch-status-panel-sliding-surface"]');
                  if (panel && panel !== window.__museObservedPanel) {
                    window.__museObservedPanel = panel;
                    observer.observe(panel, { childList: true, subtree: true });
                  }
                }

                function startObserver() {
                  observer.disconnect();
                  window.__museObservedPanel = null;
                  window.__museObservedMain = null;
                  if (document.body) {
                    observer.observe(document.body, { childList: true });
                  }
                  var titleEl = document.querySelector('title');
                  if (titleEl) {
                    observer.observe(titleEl, { childList: true, characterData: true });
                  }
                  bindObserverTargets();
                }

                window.__museSetObserverActive = function(active) {
                  window.__museObserverActive = !!active;
                  if (!active) {
                    if (observerTimer) clearTimeout(observerTimer);
                    observerTimer = null;
                    if (window.__musePostChatTimer) clearTimeout(window.__musePostChatTimer);
                    observer.disconnect();
                    window.__museObservedPanel = null;
                    window.__museObservedMain = null;
                    return;
                  }
                  window.__museLastAssistantCount = assistantMessages().length;
                  startObserver();
                  scheduleObserverWork();
                };

                setTimeout(function() {
                  window.__musePageSettled = true;
                  window.__museLastAssistantCount = assistantMessages().length;
                  if (window.__museObserverActive) {
                    detectIdentity();
                    detectPanelState();
                  }
                }, 2500);

                if (window.__museObserverActive) {
                  startObserver();
                }
              }

              if (!window.__museInitialSyncScheduled) {
                window.__museInitialSyncScheduled = true;
                setTimeout(function() {
                  if (window.__museObserverActive) window.__museSyncUsageNow(false);
                }, 1400);
              }
            })();
        """.trimIndent()
    }
}
