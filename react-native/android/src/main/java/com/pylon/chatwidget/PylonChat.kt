package com.pylon.chatwidget

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.content.ActivityNotFoundException
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/**
 * Custom WebView widget for Pylon Chat
 */
@SuppressLint("SetJavaScriptEnabled")
class PylonChat : FrameLayout {
    
    private val config: PylonConfig
    private var user: PylonUser?
    
    /**
     * Create a PylonChat view with explicit configuration and user.
     * This is the recommended constructor for React Native and programmatic usage.
     */
    @JvmOverloads
    constructor(
        context: Context,
        config: PylonConfig,
        user: PylonUser? = null
    ) : super(context) {
        this.config = config
        this.user = user
        initialize()
    }
    
    /**
     * XML/AttributeSet constructor - uses singleton Pylon configuration.
     * Only for compatibility with XML layouts.
     */
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0
    ) : super(context, attrs, defStyleAttr) {
        this.config = Pylon.requireConfig()
        this.user = Pylon.currentUser()
        initialize()
    }

    companion object {
        private const val TAG = "PylonWidget"
        private const val FILE_CHOOSER_REQUEST_CODE = 0x5043 // "PC" in hex

        enum class InteractiveElementId(val selector: String) {
            FAB("pylon-chat-bubble"),
            SURVEY("pylon-chat-popup-survey"),
            MESSAGE("pylon-chat-popup-message")
        }

        private var activeFilePathCallback: ValueCallback<Array<Uri>>? = null

        /**
         * Handle the file chooser result. Call this from your Activity's onActivityResult
         * or from the ActivityResultLauncher callback.
         */
        @Deprecated("Use handleActivityResult instead", ReplaceWith("handleActivityResult(resultCode, data)"))
        @JvmStatic
        fun handleFileChooserResult(resultCode: Int, data: Intent?) {
            handleActivityResult(resultCode, data)
        }

        /**
         * Consume an activity result if it belongs to a pending file picker request.
         * Returns true when the SDK handled the result.
         */
        @JvmStatic
        fun handleActivityResult(resultCode: Int, data: Intent?): Boolean {
            val callback = activeFilePathCallback
            activeFilePathCallback = null

            if (callback == null) {
                Log.w(TAG, "No active file chooser callback")
                return false
            }

            if (resultCode == Activity.RESULT_OK && data != null) {
                val result = when {
                    data.dataString != null -> arrayOf(data.dataString!!.toUri())
                    data.clipData != null -> {
                        val count = data.clipData!!.itemCount
                        Array(count) { i -> data.clipData!!.getItemAt(i).uri }
                    }
                    data.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                callback.onReceiveValue(result)
            } else {
                callback.onReceiveValue(null)
            }

            return true
        }
    }

    private val webView: WebView = WebView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }
    private var listener: PylonChatListener? = null
    private var hasStartedLoading = false
    private var isLoaded = false
    private var isChatWindowOpen = false
    // Shared only with the main frame's inline script so the legacy bridge can reject calls from iframes.
    private var legacyBridgeToken = UUID.randomUUID().toString()
    private var insetsHost: View? = null

    private val interactiveBounds = InteractiveElementId.entries
        .associate { it.selector to Rect() }
        .toMap()

    private val debugOverlay = DebugOverlayView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        visibility = View.GONE
    }

    private fun initialize() {
        addView(webView)
        if (config.debugMode) {
            addView(debugOverlay)
            debugOverlay.visibility = View.VISIBLE
            debugOverlay.bounds = interactiveBounds
        }
        setupWebView()
        observeKeyboardInsets()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ViewCompat.requestApplyInsets(this)
        ensurePylonLoaded()
    }

    /**
     * Shrink the WebView to sit above the soft keyboard so the web viewport becomes the
     * visible area and the widget condenses the chat to fit. The WebView's own viewport
     * doesn't shrink for the IME, and under edge-to-edge (targetSdk 35+) the window isn't
     * resized either, so we track the IME inset and apply it as the WebView's bottom margin.
     *
     * We resize once per keyboard show/hide (not per animation frame): each resize forces
     * the web content to reflow, and reflowing every frame lags behind the native slide and
     * looks like the chat thrashing. A single resize lets the OS animate the keyboard over
     * the already-condensed chat smoothly.
     *
     * The listener is attached to the Activity content view, not this view: hosts like
     * Jetpack Compose consume window insets before they reach an embedded child, so a
     * listener on the WebView's own parent never fires.
     */
    private fun observeKeyboardInsets() {
        val host = findActivity()?.findViewById<View>(android.R.id.content) ?: this
        insetsHost = host
        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
            setKeyboardOverlap(insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
            insets
        }
    }

    private fun findActivity(): Activity? {
        var ctx: Context? = context
        while (ctx is android.content.ContextWrapper) {
            if (ctx is Activity) {
                return ctx
            }
            ctx = ctx.baseContext
        }
        return null
    }

    private fun setKeyboardOverlap(overlap: Int) {
        val params = webView.layoutParams as? LayoutParams ?: return
        if (params.bottomMargin != overlap) {
            params.bottomMargin = overlap
            webView.layoutParams = params
        }
    }

    /**
     * Check if a touch at the given coordinates should be handled by this view.
     * Used by wrappers (e.g. React Native) to determine touch pass-through behavior.
     */
    fun shouldHandleTouchAt(x: Float, y: Float): Boolean {
        if (isChatWindowOpen) {
            return true
        }

        val (ix, iy) = x.toInt() to y.toInt()
        return interactiveBounds.any { (_, bounds) ->
            !bounds.isEmpty && bounds.contains(ix, iy)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isChatWindowOpen) {
            return super.dispatchTouchEvent(ev)
        }

        val (x, y) = ev.x.toInt() to ev.y.toInt()
        val shouldHandleTap = interactiveBounds.any { (_, bounds) ->
            !bounds.isEmpty && bounds.contains(x, y)
        }

        return if (shouldHandleTap) {
            super.dispatchTouchEvent(ev)
        } else {
            false
        }
    }

    private fun setupWebView() {
        webView.fitsSystemWindows = true
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.setBackgroundColor(Color.TRANSPARENT)

        webView.webViewClient = object : WebViewClient() {
            // Keep the top-level page (which holds the PylonNative bridge) on Pylon's origins.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null) {
                    return true
                }
                val uri = request.url
                if (!request.isForMainFrame || isAllowedOrigin(uri)) {
                    return false
                }
                openExternally(uri)
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                log("Page finished loading")

                if (!isLoaded) {
                    isLoaded = true
                    initializePylon()
                    listener?.onPylonLoaded()
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                val errorMsg = error?.description?.toString() ?: "Unknown error"
                log("WebView Error: $errorMsg")
                listener?.onPylonError(errorMsg)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage?.let { msg ->
                    if (config.enableLogging) {
                        val logMessage = "[${msg.messageLevel()}] ${msg.sourceId()}:${msg.lineNumber()} - ${msg.message()}"
                        Log.d(TAG, logMessage)
                    }
                }
                return true
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                val href = view?.handler?.obtainMessage()
                view?.requestFocusNodeHref(href)

                href?.data?.getString("url")?.takeIf { it.isNotEmpty() }?.let {
                    openExternally(it.toUri())
                }

                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                activeFilePathCallback?.onReceiveValue(null)
                activeFilePathCallback = filePathCallback

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    val acceptTypes = fileChooserParams?.acceptTypes
                    type = when {
                        acceptTypes.isNullOrEmpty() -> "*/*"
                        acceptTypes.size == 1 -> acceptTypes[0].ifEmpty { "*/*" }
                        else -> "*/*"
                    }
                    if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }

                val chooserIntent = Intent.createChooser(intent, "Choose File")

                return try {
                    if (context is Activity) {
                        (context as Activity).startActivityForResult(chooserIntent, FILE_CHOOSER_REQUEST_CODE)
                    } else {
                        chooserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(chooserIntent)
                        log(
                            "File chooser launched from non-Activity context. " +
                                "Developers should call PylonChat.handleFileChooserResult() " +
                                "from their Activity's onActivityResult or use ActivityResultLauncher"
                        )
                        listener?.onFileChooserLaunched(FILE_CHOOSER_REQUEST_CODE)
                    }
                    true
                } catch (e: Exception) {
                    log("Cannot open file chooser: ${e.message}")
                    filePathCallback?.onReceiveValue(null)
                    activeFilePathCallback = null
                    false
                }
            }
        }

        attachBridge()
    }

    // Exposes window.PylonNative only to the main frame on Pylon's origins.
    private fun attachBridge() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            // Older WebViews expose this interface to every frame, so messages must carry the main frame's token.
            webView.addJavascriptInterface(LegacyBridge(), "PylonNative")
            return
        }
        val allowedOriginRules = listOf(config.widgetBaseUrl, config.widgetScriptUrl)
            .map { it.toUri() }
            .filter { !it.scheme.isNullOrEmpty() && !it.host.isNullOrEmpty() }
            .map { uri -> "${uri.scheme}://${uri.host}" + if (uri.port != -1) ":${uri.port}" else "" }
            .toSet()
        try {
            WebViewCompat.addWebMessageListener(webView, "PylonNative", allowedOriginRules) { _, message, _, isMainFrame, _ ->
                if (isMainFrame) {
                    message.data?.let { data -> parseBridgeMessage(data)?.let { handleBridgeMessage(it) } }
                }
            }
        } catch (e: IllegalArgumentException) {
            log("Invalid bridge origin rules: ${e.message}")
        }
    }

    private inner class LegacyBridge {
        @JavascriptInterface
        fun postMessage(data: String) {
            post {
                val pageUrl = webView.url ?: return@post
                val message = parseBridgeMessage(data) ?: return@post
                val token = message.optString("bridgeToken").toByteArray()
                if (isAllowedOrigin(pageUrl.toUri()) && MessageDigest.isEqual(token, legacyBridgeToken.toByteArray())) {
                    handleBridgeMessage(message)
                }
            }
        }
    }

    private fun parseBridgeMessage(data: String): JSONObject? {
        return try {
            JSONObject(data)
        } catch (e: JSONException) {
            log("Ignoring malformed bridge message")
            null
        }
    }

    private fun handleBridgeMessage(message: JSONObject) {
        when (message.optString("type")) {
            "log" -> log(message.optString("message"))
            "onInitialized" -> listener?.onPylonInitialized()
            "onReady" -> listener?.onPylonReady()
            "onChatWindowOpened" -> {
                isChatWindowOpen = true
                listener?.onChatOpened()
            }
            "onChatWindowClosed" -> {
                isChatWindowOpen = false
                listener?.onChatClosed()
            }
            "onInteractiveElementUpdate" -> {
                val selector = message.optString("selector")
                log("Finding interactive bounds for: $selector")
                findInteractiveElementPosition(selector)
            }
            "updateInteractiveBounds" -> {
                val selector = message.optString("selector")
                val left = message.optDouble("left", 0.0).toFloat()
                val top = message.optDouble("top", 0.0).toFloat()
                val right = message.optDouble("right", 0.0).toFloat()
                val bottom = message.optDouble("bottom", 0.0).toFloat()
                log("Updating interactive bounds for: $selector ($left, $top) - ($right, $bottom)")
                interactiveBounds[selector]?.set(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
                listener?.onInteractiveBoundsChanged(selector, left, top, right, bottom)
                if (config.debugMode) {
                    debugOverlay.bounds = interactiveBounds
                }
            }
            "onUnreadCountChanged" -> listener?.onUnreadCountChanged(message.optInt("unreadCount", 0))
            else -> log("Ignoring unknown bridge message")
        }
    }

    private fun isAllowedOrigin(uri: Uri): Boolean {
        val allowedOrigins = listOf(config.widgetBaseUrl, config.widgetScriptUrl).map { it.toUri() }
        return allowedOrigins.any { allowed ->
            uri.scheme.equals(allowed.scheme, ignoreCase = true) &&
                uri.host.equals(allowed.host, ignoreCase = true) &&
                uri.port == allowed.port
        }
    }

    private fun openExternally(uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme !in setOf("http", "https", "mailto", "tel")) {
            log("Blocked link with unsupported scheme: $scheme")
            return
        }
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            log("No activity to open link: ${e.message}")
        }
    }

    private fun log(message: String) {
        if (config.enableLogging) {
            Log.d(TAG, message)
        }
    }

    private fun findInteractiveElementPosition(selector: String) {
        val jsCode = """
            javascript:(function() {
                var selector = ${jsString(selector)};
                var element = document.getElementById(selector);
                var dpr = window.devicePixelRatio || 1;
                var rect = element ? element.getBoundingClientRect() : null;
                
                var visible = rect !== null && rect.width > 0;
                window.pylonNativePost({
                    type: 'updateInteractiveBounds',
                    selector: selector,
                    left: visible ? rect.left * dpr : 0,
                    top: visible ? rect.top * dpr : 0,
                    right: visible ? rect.right * dpr : 0,
                    bottom: visible ? rect.bottom * dpr : 0
                });
            })();
        """.trimIndent()

        webView.evaluateJavascript(jsCode, null)
    }

    /**
     * Public API to force loading (or reloading) the pylon HTML manually.
     */
    fun loadPylon(forceReload: Boolean = false) {
        ensurePylonLoaded(forceReload)
    }

    internal fun ensurePylonLoaded(forceReload: Boolean = false) {
        if (forceReload) {
            hasStartedLoading = false
            isLoaded = false
        }

        if (hasStartedLoading) return

        legacyBridgeToken = UUID.randomUUID().toString()
        val html = generateHtml(config, user)
        hasStartedLoading = true
        webView.loadDataWithBaseURL(
            config.widgetBaseUrl,
            html,
            "text/html",
            "UTF-8",
            config.widgetBaseUrl
        )
    }

    private fun initializePylon() {
        val settingsObject = buildChatSettings(config, user)
        val jsCode = """
            javascript:(function() {
                if (!window.pylon) {
                    window.pylon = {};
                }
                window.pylon.debug = ${config.debugMode};
                window.pylon.chat_settings = $settingsObject;

                if (window.Pylon) {
                    window.Pylon('onShow', function() {
                        window.pylonNativePost({ type: 'onChatWindowOpened' });
                    });

                    window.Pylon('onHide', function() {
                        window.pylonNativePost({ type: 'onChatWindowClosed' });
                    });

                    window.Pylon('onShowChatBubble', function() {
                        window.pylonNativePost({ type: 'onInteractiveElementUpdate', selector: ${jsString(InteractiveElementId.FAB.selector)} });
                        window.pylonNativePost({ type: 'onInteractiveElementUpdate', selector: ${jsString(InteractiveElementId.MESSAGE.selector)} });
                    });

                    window.Pylon('onHideChatBubble', function() {
                        window.pylonNativePost({ type: 'onInteractiveElementUpdate', selector: ${jsString(InteractiveElementId.FAB.selector)} });
                        window.pylonNativePost({ type: 'onInteractiveElementUpdate', selector: ${jsString(InteractiveElementId.MESSAGE.selector)} });
                    });

                    window.Pylon('onPopupSurveyVisibilityChange', function(isShowing) {
                        window.pylonNativePost({ type: 'onInteractiveElementUpdate', selector: ${jsString(InteractiveElementId.SURVEY.selector)} });
                    });

                    window.Pylon('onPopupMessageVisibilityChange', function(isShowing) {
                        window.pylonNativePost({ type: 'onInteractiveElementUpdate', selector: ${jsString(InteractiveElementId.MESSAGE.selector)} });
                    });

                    window.Pylon('onChangeUnreadMessagesCount', function(unreadCount) {
                        window.pylonNativePost({ type: 'onUnreadCountChanged', unreadCount: unreadCount });
                    });
                }

                window.pylonNativePost({ type: 'onInitialized' });
            })();
        """.trimIndent()

        webView.evaluateJavascript(jsCode, null)
    }

    fun openChat() {
        webView.evaluateJavascript("javascript:if(window.Pylon) { window.Pylon('show'); }", null)
    }

    fun closeChat() {
        webView.evaluateJavascript("javascript:if(window.Pylon) { window.Pylon('hide'); }", null)
    }

    fun showChatBubble() {
        webView.evaluateJavascript("javascript:if(window.Pylon) { window.Pylon('showChatBubble'); }", null)
    }

    fun hideChatBubble() {
        webView.evaluateJavascript("javascript:if(window.Pylon) { window.Pylon('hideChatBubble'); }", null)
    }

    fun setNewIssueCustomFields(fields: Map<String, Any?>) {
        val json = fields.toJsonString()
        invokePylonCommand("setNewIssueCustomFields", json)
    }

    fun setTicketFormFields(fields: Map<String, Any?>) {
        val json = fields.toJsonString()
        invokePylonCommand("setTicketFormFields", json)
    }

    fun showNewMessage(message: String, isHtml: Boolean = false) {
        val messageArg = jsString(message)
        if (isHtml) {
            invokePylonCommand("showNewMessage", messageArg, "{ isHtml: true }")
        } else {
            invokePylonCommand("showNewMessage", messageArg)
        }
    }

    fun showTicketForm(ticketFormSlug: String) {
        val slugArg = jsString(ticketFormSlug)
        invokePylonCommand("showTicketForm", slugArg)
    }

    fun showKnowledgeBaseArticle(articleId: String) {
        val idArg = jsString(articleId)
        invokePylonCommand("showKnowledgeBaseArticle", idArg)
    }
    
    fun clickElementBySelector(selector: String) {
        // Trigger a click on the element with the given ID selector.
        // Used by React Native's Android proxy-based touch pass-through system.
        val jsCode = """
            (function() {
                var element = document.getElementById(${jsString(selector)});
                if (element && element.click) {
                    element.click();
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(jsCode, null)
    }

    fun updateEmailHash(emailHash: String?) {
        Pylon.setEmailHash(emailHash)
        initializePylon()
    }

    fun updateUser(user: PylonUser) {
        Pylon.setUser(user)
        initializePylon()
    }

    fun setListener(listener: PylonChatListener?) {
        this.listener = listener
    }
    
    /**
     * Update the user for this chat instance and reload.
     */
    fun setUser(user: PylonUser?) {
        this.user = user
        if (isLoaded) {
            initializePylon()
        }
    }
    
    /**
     * Update the email hash for the current user.
     */
    fun setEmailHash(emailHash: String?) {
        val currentUser = this.user ?: error("Set user before calling setEmailHash().")
        setUser(currentUser.copy(emailHash = emailHash))
    }

    fun setPylonListener(listener: PylonChatListener) {
        setListener(listener)
    }

    fun destroy() {
        activeFilePathCallback?.onReceiveValue(null)
        activeFilePathCallback = null
        listener = null
        insetsHost?.let {
            ViewCompat.setOnApplyWindowInsetsListener(it, null)
        }
        insetsHost = null
        webView.destroy()
    }

    private fun invokePylonCommand(command: String, vararg arguments: String) {
        val allArgs = listOf(jsString(command)) + arguments
        val script = "javascript:if(window.Pylon){ window.Pylon(${allArgs.joinToString(separator = ", ")}); }"
        webView.evaluateJavascript(script, null)
    }

    private fun Map<String, Any?>.toJsonString(): String {
        val json = JSONObject()
        for ((key, value) in this) {
            json.put(key, JSONObject.wrap(value) ?: value?.toString() ?: JSONObject.NULL)
        }
        return json.toString().forInlineScript()
    }

    private fun jsString(value: String): String = JSONObject.quote(value).forInlineScript()

    /** Escapes characters that could end an inline `<script>` block or a JS string literal. */
    private fun String.forInlineScript(): String = this
        .replace("<", "\\u003c")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")

    private fun generateHtml(config: PylonConfig, user: PylonUser?): String {

        val chatSettings = buildChatSettings(config, user)

        val primaryColorStyles = config.primaryColor?.let {
            """
                :root {
                    --pylon-primary-color: $it;
                }
            """.trimIndent()
        } ?: ""

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                <style>
                    body {
                        margin: 0;
                        padding: 0;
                        padding-top: env(safe-area-inset-top);
                        padding-bottom: env(safe-area-inset-bottom);
                        padding-right: env(safe-area-inset-right);
                        padding-left: env(safe-area-inset-left);
                        background-color: transparent;
                        font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
                        pointer-events: none;
                    }
                    .pylon-widget, [id*="pylon"], [class*="pylon"] {
                        pointer-events: auto !important;
                    }
                    $primaryColorStyles
                </style>
            </head>
            <body>
                <script>
                    (function() {
                        var bridgeToken = ${jsString(legacyBridgeToken)};
                        window.pylonNativePost = function(message) {
                            if (window.PylonNative) {
                                message.bridgeToken = bridgeToken;
                                window.PylonNative.postMessage(JSON.stringify(message));
                            }
                        };
                    })();
                    if (!window.pylon) {
                        window.pylon = {};
                    }
                    window.pylon.debug = ${config.debugMode};
                    window.pylon.chat_settings = $chatSettings;
                </script>
                <script>
                    (function(){
                        var e=window;
                        var t=document;
                        var n=function(){n.e(arguments)};
                        n.q=[];
                        n.e=function(e){n.q.push(e)};
                        e.Pylon=n;
                        var r=function(){
                            var e=t.createElement("script");
                            e.setAttribute("type","text/javascript");
                            e.setAttribute("async","true");
                            e.setAttribute("src",${jsString(config.widgetScriptUrl)});
                            var n=t.getElementsByTagName("script")[0];
                            n.parentNode.insertBefore(e,n)
                        };
                        if(t.readyState==="complete"){r()}
                        else if(e.addEventListener){e.addEventListener("load",r,false)}
                    })();
                </script>
                <script>
                    window.pylonReady = function() {
                        window.pylonNativePost({ type: 'onReady' });
                    };
                    if (window.Pylon) {
                        window.pylonReady();
                    }
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildChatSettings(config: PylonConfig, user: PylonUser?): String {
        val settings = JSONObject()
        settings.put("app_id", config.appId)
        config.primaryColor?.let { settings.put("primary_color", it) }
        if (user != null) {
            settings.put("email", user.email)
            settings.put("name", user.name)
            user.avatarUrl?.let { settings.put("avatar_url", it) }
            user.emailHash?.let { settings.put("email_hash", it) }
            user.accountId?.let { settings.put("account_id", it) }
            user.accountExternalId?.let { settings.put("account_external_id", it) }
        }
        return settings.toString().forInlineScript()
    }
}
