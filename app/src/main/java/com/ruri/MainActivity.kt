package com.ruri

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.pm.PackageManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val chatExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var importFileCallback: ValueCallback<Array<Uri>>? = null
    @Volatile private var activityResumed = false
    private var pendingMessageId: String? = null
    private val importFileRequestCode = 2002

    /** Files she may rewrite about herself. Episodic memory is deliberately absent. */
    // Files the Commander edits about her from the interface. The scene rules belong here: the
    // examples are his taste, and taste cannot be shipped in an APK.
    private val selfDescribingPaths = setOf(
        "core/character.json", "core/appearance.json", SceneRules.PATH
    )

    /** Foreground retry timer. Nothing is retried while the screen is off (see onPause). */
    private val autoRetry = Runnable { attemptPendingTurn() }
    private var retryScheduled = false

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileManager.init(filesDir)
        // Single route, canonical provider section. Never touches memory files.
        Route.ensure(filesDir)
        Notifier.init(this)
        pendingMessageId = intent?.getStringExtra("message_id")
        NetState.register(this)

        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = true
        web.settings.allowFileAccessFromFileURLs = false
        web.settings.allowUniversalAccessFromFileURLs = false
        web.settings.javaScriptCanOpenWindowsAutomatically = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) web.settings.safeBrowsingEnabled = true
        web.webViewClient = object : WebViewClient() {
            private fun isTrustedLocalAsset(url: String?): Boolean =
                url == "file:///android_asset/index.html"

            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                val target = request?.url?.toString()
                if (isTrustedLocalAsset(target)) return false
                if (target != null && (target.startsWith("https://") || target.startsWith("http://"))) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target))) }
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (!isTrustedLocalAsset(url)) {
                    view?.stopLoading()
                    return
                }
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!isTrustedLocalAsset(url)) return
                super.onPageFinished(view, url)
                web.evaluateJavascript("window.startOnboarding && window.startOnboarding()", null)
                pushQueueState()
                openPendingMessageIfReady()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                importFileCallback?.onReceiveValue(null)
                importFileCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    if (intent.action == Intent.ACTION_GET_CONTENT ||
                        intent.action == Intent.ACTION_OPEN_DOCUMENT) {
                        intent.addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    // The page asks for ".pdf,.docx,.odt,.txt,.md". Android derives MIME filters
                    // from that list, but ".md" has no registered MIME type here, so the system
                    // picker greys markdown files out and they cannot be selected at all. Images
                    // keep their filter; everything else is offered unfiltered and validated by
                    // content when read.
                    val accept = fileChooserParams?.acceptTypes?.joinToString(" ")?.lowercase() ?: ""
                    if (accept.contains("image/")) {
                        intent.type = "image/*"
                        intent.removeExtra(Intent.EXTRA_MIME_TYPES)
                    } else if (accept.isNotBlank()) {
                        // "*/*" alone still hides nothing, and the extra MIME list would
                        // re-apply the same broken filter, so both are cleared.
                        intent.type = "*/*"
                        intent.removeExtra(Intent.EXTRA_MIME_TYPES)
                    }
                    startActivityForResult(intent, importFileRequestCode)
                    true
                } catch (e: Exception) {
                    importFileCallback?.onReceiveValue(null)
                    importFileCallback = null
                    Toast.makeText(this@MainActivity, "Не удалось открыть выбор файла: ${e.message}", Toast.LENGTH_LONG).show()
                    false
                }
            }
        }
        web.addJavascriptInterface(Bridge(), "Ruri")

        NetState.refresh(this)
        val onboardingDone = runCatching {
            JSONObject(FileManager.read(filesDir, "memory/L4_state.json")).optBoolean("onboarding_done", false)
        }.getOrDefault(false)
        if (!onboardingDone) requestNotificationPermission()
        try { LifeScheduler.ensurePeriodic(this) }
        catch (e: Exception) { android.util.Log.e("Ruri", "Could not schedule periodic life", e) }
        startRuriService()
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingMessageId = intent.getStringExtra("message_id")
        openPendingMessageIfReady()
    }

    private fun openPendingMessageIfReady() {
        val id = pendingMessageId ?: return
        if (!::web.isInitialized) return
        pendingMessageId = null
        web.evaluateJavascript(
            "window.openMessageById && window.openMessageById(" + JSONObject.quote(id) + ")",
            null
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == importFileRequestCode) {
            val callback = importFileCallback
            importFileCallback = null
            val result = if (resultCode == RESULT_OK) {
                val uri = data?.data
                if (uri != null) arrayOf(uri) else null
            } else null
            callback?.onReceiveValue(result)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        NetState.refresh(this)
        if (::web.isInitialized) {
            runCatching { Bridge().markCommanderSeen() }
            web.evaluateJavascript("window.refreshOnboarding && window.refreshOnboarding()", null)
            web.evaluateJavascript("window.refreshAlarmAccess && window.refreshAlarmAccess()", null)
        }
        // Re-evaluate exact-alarm permission after returning from Android Settings and upgrade
        // pending alarms from approximate to exact when the Commander grants it.
        runCatching { AlarmScheduler.restore(this) }
        if (CommanderReplyQueue.hasPending(filesDir)) attemptPendingTurn()
        pushQueueState()
    }

    override fun onPause() {
        activityResumed = false
        // Do not retry while the screen is off or the app is in the background.
        mainHandler.removeCallbacks(autoRetry)
        retryScheduled = false
        try { BackupPolicy.maybeRolling(this, "pause") }
        catch (e: Exception) { android.util.Log.w("Ruri", "Pause rolling backup failed", e) }
        super.onPause()
    }

    override fun onDestroy() {
        // Without this, every configuration change leaked an Activity, a WebView and a worker
        // thread, and a turn finishing afterwards called into a destroyed Activity.
        runCatching { mainHandler.removeCallbacksAndMessages(null) }
        runCatching { chatExecutor.shutdownNow() }
        runCatching { if (::web.isInitialized) web.destroy() }
        // Reference counted: the foreground service keeps its own registration.
        runCatching { NetState.unregister() }
        super.onDestroy()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    private fun startRuriService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, RuriService::class.java))
        } catch (e: Exception) {
            android.util.Log.e("Ruri", "Foreground service start failed", e)
            Toast.makeText(this, "Не удалось запустить фоновую службу", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------ retry plumbing

    /**
     * Runs the queued turn. Transient failures schedule another attempt in ten seconds;
     * terminal failures stop here and wait for the «ПОВТОРИТЬ» button.
     */
    private fun attemptPendingTurn() {
        retryScheduled = false
        // No screen gate. The Commander's requirement is that she keeps working and answering
        // regardless of whether the screen is on: the durable WorkManager path already runs in
        // the background, and refusing here only delayed the in-process copy of the same work.
        if (!CommanderReplyQueue.hasPending(filesDir)) {
            pushQueueState()
            return
        }
        val battery = BatteryLevel.get(this)
        chatExecutor.execute {
            val outcome = runCatching { ChatEngine.respond(filesDir, null, battery) }
            outcome.onSuccess { reply ->
                val messageId = ChatEngine.lastSavedReplyId()
                mainHandler.post {
                    if (!activityResumed && !messageId.isNullOrBlank()) {
                        Notifier.thought(this, reply, messageId)
                    }
                    if (::web.isInitialized) web.evaluateJavascript(
                        "window.onNativeChatResult && window.onNativeChatResult(" +
                            JSONObject.quote("auto") + "," + JSONObject.quote(reply) + ",null)", null
                    )
                }
            }
            outcome.onFailure { error ->
                val failure = error as? ChatEngine.ModelRequestFailure
                val kind = failure?.failureKind ?: "unexpected"
                scheduleRetryIfNeeded(kind)
                mainHandler.post {
                    if (::web.isInitialized) web.evaluateJavascript(
                        "window.onNativeChatError && window.onNativeChatError(" +
                            JSONObject.quote("auto") + "," + errorPayload(kind, error.message.orEmpty()) + ")",
                        null
                    )
                }
            }
            mainHandler.post { pushQueueState() }
        }
    }

    private fun scheduleRetryIfNeeded(kind: String) {
        if (!RetryPolicy.isRetryable(kind)) return
        val delay = CommanderReplyQueue.nextDelayMs(filesDir) ?: return
        // Durable scheduling first: WorkManager keeps retrying while the screen is off or the
        // app is in the background, so a locked phone never stalls a pending reply.
        runCatching { LifeScheduler.scheduleCommanderReplyRetry(this, delay) }
        // Also arm the in-process timer while backgrounded: a live process should not idle.
        synchronized(this) {
            if (retryScheduled) return
            retryScheduled = true
        }
        mainHandler.postDelayed(autoRetry, delay.coerceAtLeast(1_000L))
    }

    private fun errorPayload(kind: String, message: String): String {
        val status = CommanderReplyQueue.status(filesDir)
        return JSONObject()
            .put("kind", kind)
            .put("retryable", RetryPolicy.isRetryable(kind))
            .put("label", RetryPolicy.label(kind))
            .put("message", message)
            .put("explanation", RetryPolicy.explain(kind))
            .put("next_retry_at", status.optLong("next_attempt_at", 0L))
            .put("attempt", status.optInt("attempts", 0))
            .toString()
    }

    private fun pushQueueState() {
        if (!::web.isInitialized) return
        val status = CommanderReplyQueue.status(filesDir)
        web.evaluateJavascript(
            "window.onNativeQueueState && window.onNativeQueueState(" + JSONObject.quote(status.toString()) + ")",
            null
        )
    }

    inner class Bridge {
        @JavascriptInterface
        fun getDiagnostics(): String = Diagnostics.run(this@MainActivity)

        @JavascriptInterface
        fun runDiagnostics(): String {
            return try { Diagnostics.runLive(this@MainActivity) }
            catch (e: Exception) { "{\"ok\":false,\"verdict\":" + JSONObject.quote(e.message ?: "diagnostics failed") + "}" }
        }

        @JavascriptInterface
        fun readDiagnosticsLog(): String = Diagnostics.readLog(this@MainActivity)

        /** Uploaded documents, newest name last. */
        @JavascriptInterface
        fun listDocuments(): String = org.json.JSONArray(DocReader.list(filesDir)).toString()

        /** Vision capability: true / false / null (never checked). */
        @JavascriptInterface
        fun visionStatus(): String = JSONObject()
            .put("supported", Vision.supportState(filesDir)?.toString() ?: "unknown")
            .put("reason", Vision.lastReason(filesDir))
            .put("line", Vision.statusLine(filesDir))
            .toString()

        @JavascriptInterface
        fun checkVisionSupport(): String {
            return try {
                val (supported, reason) = Vision.probe(filesDir, force = true)
                JSONObject().put("supported", supported).put("reason", reason)
                    .put("line", Vision.statusLine(filesDir)).toString()
            } catch (e: Exception) {
                JSONObject().put("supported", false)
                    .put("reason", e.message ?: "проверка не удалась").toString()
            }
        }

        /**
         * Describes an image the Commander attached. Returns JSON with text or the reason why
         * it could not be described.
         */
        @JavascriptInterface
        fun describeImage(name: String, base64: String): String {
            return try {
                val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                val mime = Vision.mimeOf(bytes)
                    ?: return JSONObject().put("ok", false)
                        .put("error", "Это не изображение (PNG, JPEG, WebP или GIF)").toString()
                val (text, reason) = Vision.describeDetailed(
                    filesDir, bytes, mime,
                    "Опиши изображение подробно: что на нём, люди и их позы, текст на картинке, " +
                        "стиль и настроение. Не выдумывай детали, которых не видно."
                )
                if (text == null) {
                    JSONObject().put("ok", false).put("error", reason).toString()
                } else {
                    // The description is the attachment's text, so the chat can persist it.
                    JSONObject().put("ok", true).put("text", text)
                        .put("name", name.take(120)).toString()
                }
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "не удалось").toString()
            }
        }

        /**
         * Stores a document chosen in the WebView. Bytes arrive base64-encoded because the
         * JavaScript bridge only carries strings.
         */
        @JavascriptInterface
        fun saveDocument(name: String, base64: String): String {
            return try {
                require(name.isNotBlank()) { "Имя файла пусто" }
                require(base64.isNotBlank()) { "Файл пуст" }
                val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                val stored = DocReader.store(filesDir, name, bytes)
                val (ok, preview) = DocReader.read(filesDir, stored, 0)
                JSONObject()
                    .put("ok", true)
                    .put("name", stored)
                    .put("pages", if (ok) pageCount(stored) else 0)
                    .put("preview", if (ok) preview.take(400) else "")
                    .put("error", if (ok) "" else preview)
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "не удалось сохранить").toString()
            }
        }

        private fun pageCount(name: String): Int {
            val file = File(File(filesDir, DocReader.DIR), name)
            if (!file.isFile) return 0
            return runCatching {
                val text = DocReader.extract(file.readBytes(), name)
                DocReader.paginate(text).size
            }.getOrDefault(0)
        }

        @JavascriptInterface
        fun deleteDocument(name: String): String {
            return try {
                val file = File(File(filesDir, DocReader.DIR), DocReader.sanitizeName(name))
                if (file.isFile) file.delete()
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "delete failed") }
        }

        /** Rebuild L3 from facts right now, ignoring the daily cooldown. */
        @JavascriptInterface
        fun rebuildAutobiography(): String {
            return try {
                val changed = MemoryConsolidator.rebuildNow(this@MainActivity)
                JSONObject()
                    .put("ok", changed)
                    .put("summary", runCatching {
                        JSONObject(FileManager.read(filesDir, "memory/L3_summary.json"))
                            .optString("summary")
                    }.getOrDefault(""))
                    .toString()
            } catch (e: Exception) {
                JSONObject().put("ok", false)
                    .put("error", e.message ?: "rebuild failed").toString()
            }
        }

        @JavascriptInterface
        fun queueStatus(): String = CommanderReplyQueue.status(filesDir).toString()

        /** Chat style switch: false = messenger conversation, true = scene role-play. */
        @JavascriptInterface
        fun roleplayMode(): Boolean = ChatStyle.roleplayEnabled(filesDir)

        /** Commander-set completion cap. 0 keeps the per-mode default. */
        // ------------------------------------------------------------ appearance proposals

        /** Undecided appearance changes, plus the recent decisions. */
        @JavascriptInterface
        fun listAppearanceProposals(): String = JSONObject()
            .put("pending", AppearanceChange.pending(filesDir))
            .put("all", AppearanceChange.all(filesDir))
            .put("fields", JSONArray().also { array ->
                ChatStyle.appearanceFields().forEach { (key, label) ->
                    array.put(JSONObject().put("key", key).put("label", label))
                }
            })
            .toString()

        @JavascriptInterface
        fun approveAppearanceProposal(id: String): String {
            return try {
                if (AppearanceChange.approve(filesDir, id)) "OK" else "ERROR: предложение не найдено"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "approve failed") }
        }

        @JavascriptInterface
        fun rejectAppearanceProposal(id: String, reason: String): String {
            return try {
                if (AppearanceChange.reject(filesDir, id, reason)) "OK" else "ERROR: предложение не найдено"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "reject failed") }
        }

        @JavascriptInterface
        fun revertAppearanceChange(id: String): String {
            return try {
                if (AppearanceChange.revert(filesDir, id)) "OK" else "ERROR: нечего откатывать"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "revert failed") }
        }

        /**
         * Saves the Routeway key regardless of which provider is active.
         *
         * The key card used to require a route entry with id "routeway", but the config always
         * holds exactly one entry — the active provider's. Selecting routerai therefore made the
         * main key both invisible and unsaveable.
         */
        @JavascriptInterface
        fun setRoutewayKey(key: String): String {
            return try {
                require(key.trim().isNotBlank()) { "Ключ пуст" }
                Route.setProviderKey(filesDir, Route.ID_ROUTEWAY, key)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "key save failed") }
        }

        @JavascriptInterface
        fun routewayKeyState(): String = JSONObject()
            .put("has_key", Route.hasProviderKey(filesDir, Route.ID_ROUTEWAY))
            .put("active", Route.providerId(filesDir) == Route.ID_ROUTEWAY)
            .toString()

        /** Copies text to the system clipboard; the WebView clipboard API is unavailable here. */
        // ------------------------------------------------------------ insights / provenance

        /** Claims she derived, with the raw events behind each one. */
        @JavascriptInterface
        fun listInsights(): String {
            val out = JSONArray()
            val facts = runCatching {
                JSONObject(FileManager.read(filesDir, "memory/L1_facts.json")).optJSONArray("facts")
            }.getOrNull() ?: JSONArray()
            for (i in 0 until facts.length()) {
                val fact = facts.optJSONObject(i) ?: continue
                out.put(JSONObject(fact.toString()).put("store", "L1"))
            }
            val diary = runCatching {
                JSONObject(FileManager.read(filesDir, "memory/L2_diary.json")).optJSONArray("entries")
            }.getOrNull() ?: JSONArray()
            for (i in 0 until diary.length()) {
                val entry = diary.optJSONObject(i) ?: continue
                if (entry.optString("kind", "thought") != "thought") continue
                out.put(JSONObject(entry.toString()).put("store", "L2"))
            }
            return out.toString()
        }

        /** Raw journal events by id, so a source can be inspected verbatim. */
        @JavascriptInterface
        fun readEventsByIds(idsJson: String): String {
            return try {
                val ids = JSONArray(idsJson).let { arr ->
                    (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toSet()
                }
                if (ids.isEmpty()) return "[]"
                // Scan the tail, newest first. Reading forward from offset 0 returned the 200
                // OLDEST events, so claim sources — which always point at recent events — were
                // never found and the provenance view always said "not found".
                val out = JSONArray()
                val lines = FileManager.readLastLines(
                    filesDir, "memory/L0_raw.jsonl", maxLines = 20000, maxBytes = 16 * 1024 * 1024
                )
                for (line in lines.asReversed()) {
                    if (out.length() >= ids.size) break
                    val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
                    if (event.optString("id") !in ids) continue
                    out.put(event)
                }
                out.toString()
            } catch (e: Exception) { "[]" }
        }

        /** Marks a claim as disputed. Nothing is deleted: the trail stays visible. */
        @JavascriptInterface
        fun challengeClaim(store: String, claimId: String, reason: String): String {
            return try {
                val ok = Provenance.challenge(filesDir, store.uppercase(), claimId, reason)
                if (ok) "OK" else "ERROR: утверждение не найдено"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "challenge failed") }
        }

        @JavascriptInterface
        fun rejectClaim(store: String, claimId: String, reason: String): String {
            return try {
                val ok = Provenance.reject(filesDir, store.uppercase(), claimId, reason)
                if (ok) "OK" else "ERROR: утверждение не найдено"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "reject failed") }
        }

        @JavascriptInterface
        fun rawJournalIndex(): String = RawLog.index(filesDir).toString()

        @JavascriptInterface
        fun copyText(text: String): String {
            return try {
                require(text.isNotBlank()) { "Пустой текст" }
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("Рури", text)
                )
                // Android 13+ shows its own copy confirmation, so a toast here would duplicate it.
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "clipboard failed") }
        }

        @JavascriptInterface
        fun tokenLimit(): Int = ChatStyle.manualTokenLimit(filesDir)

        @JavascriptInterface
        fun setTokenLimit(tokens: Int): String {
            return try {
                ChatStyle.setManualTokenLimit(filesDir, tokens)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "token limit save failed") }
        }

        @JavascriptInterface
        fun maxTokenLimit(): Int = ChatStyle.MAX_TOKEN_LIMIT

        @JavascriptInterface
        fun setRoleplayMode(enabled: Boolean): String {
            return try { ChatStyle.setRoleplay(filesDir, enabled); "OK" }
            catch (e: Exception) { "ERROR: " + (e.message ?: "style switch failed") }
        }

        /** Which MeroMero variant is active: "free" or "paid". */
        @JavascriptInterface
        fun modelVariant(): String = Route.variant(filesDir)

        @JavascriptInterface
        fun setModelVariant(variant: String): String {
            return try {
                Route.setVariant(filesDir, variant)
                Route.ensure(filesDir)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "model switch failed") }
        }

        /** Provider id of the paid variant, editable in case the catalogue names it differently. */
        @JavascriptInterface
        fun paidModelId(): String = Route.paidModelId(filesDir)

        /** Model id used on routerai.ru (third provider option). */
        @JavascriptInterface
        fun routeraiModelId(): String = Route.routerAiModelId(filesDir)

        @JavascriptInterface
        fun setRouteraiModelId(id: String): String {
            return try {
                require(id.trim().isNotBlank()) { "Идентификатор модели пуст" }
                Route.setRouterAiModelId(filesDir, id)
                Route.ensure(filesDir)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "model id save failed") }
        }

        /** routerai.ru key, stored in its own slot so switching providers keeps both. */
        @JavascriptInterface
        fun setRouteraiKey(key: String): String {
            return try {
                require(key.trim().isNotBlank()) { "Ключ пуст" }
                Route.setProviderKey(filesDir, Route.ID_ROUTERAI, key)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "key save failed") }
        }

        @JavascriptInterface
        fun routeraiKeyState(): String = JSONObject()
            .put("has_key", Route.hasProviderKey(filesDir, Route.ID_ROUTERAI))
            .put("active", Route.isRouterAI(filesDir))
            .put("model", Route.routerAiModelId(filesDir))
            .toString()

        /** closerouter.dev model id and key, same slot scheme as routerai. */
        @JavascriptInterface
        fun closeRouterModelId(): String = Route.closeRouterModelId(filesDir)

        @JavascriptInterface
        fun setCloseRouterModelId(id: String): String {
            return try {
                require(id.trim().isNotBlank()) { "Идентификатор модели пуст" }
                Route.setCloseRouterModelId(filesDir, id)
                Route.ensure(filesDir)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "model id save failed") }
        }

        @JavascriptInterface
        fun setCloseRouterKey(key: String): String {
            return try {
                require(key.trim().isNotBlank()) { "Ключ пуст" }
                Route.setProviderKey(filesDir, Route.ID_CLOSEROUTER, key)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "key save failed") }
        }

        @JavascriptInterface
        fun closeRouterKeyState(): String = JSONObject()
            .put("has_key", Route.hasProviderKey(filesDir, Route.ID_CLOSEROUTER))
            .put("active", Route.isCloseRouter(filesDir))
            .put("model", Route.closeRouterModelId(filesDir))
            .toString()

        @JavascriptInterface
        fun setPaidModelId(id: String): String {
            return try {
                val trimmed = id.trim()
                require(trimmed.isNotBlank()) { "Идентификатор модели пуст" }
                Route.setPaidModelId(filesDir, trimmed)
                Route.ensure(filesDir)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "model id save failed") }
        }

        @JavascriptInterface
        fun retryPending(): String {
            return try {
                CommanderReplyQueue.manualRetry(filesDir)
                mainHandler.post { attemptPendingTurn() }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "retry failed") }
        }

        @JavascriptInterface
        fun completeChat(callbackId: String, commanderMessageId: String): String {
            if (!callbackId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return "ERROR: invalid callback"
            if (!commanderMessageId.matches(Regex("[A-Za-z0-9_-]{1,200}"))) return "ERROR: invalid message id"
            if (!ChatEngine.isCommanderMessage(filesDir, commanderMessageId)) {
                return "ERROR: Commander message not found in L0"
            }
            return dispatchChatTurn(callbackId, commanderMessageId)
        }

        /**
         * Single entry point for a WebView send: persist-or-confirm the L0 event, enqueue it,
         * then start the reply. A retry with the same id is idempotent and cannot create a
         * duplicate Commander event.
         */
        @JavascriptInterface
        fun submitCommanderMessage(callbackId: String, eventJson: String): String {
            if (!callbackId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return "ERROR: invalid callback"
            return try {
                val submitted = JSONObject(eventJson)
                val saved = ChatEngine.ensureCommanderMessage(filesDir, submitted)
                val messageId = saved.optString("id")
                dispatchChatTurn(callbackId, messageId)
            } catch (e: Exception) {
                "ERROR: " + (e.message ?: "message submission failed")
            }
        }

        /** Serialise provider turns, but start the UI watchdog only when this turn reaches the worker. */
        private fun dispatchChatTurn(callbackId: String, commanderMessageId: String): String {
            return try {
                chatExecutor.execute {
                    runCatching { CommanderReplyQueue.enqueue(filesDir, commanderMessageId) }
                    runCatching { Receipts.delivered(filesDir, commanderMessageId) }
                    runCatching { OfflineQueue.markPending(filesDir, commanderMessageId) }
                    val battery = BatteryLevel.get(this@MainActivity)
                    val outcome = runCatching {
                        ChatEngine.respond(filesDir, commanderMessageId, battery) {
                            // Start the UI watchdog only after this turn owns the global response
                            // lock, not while it waits behind a WorkManager response.
                            mainHandler.post {
                                if (::web.isInitialized) web.evaluateJavascript(
                                    "window.onNativeChatStarted && window.onNativeChatStarted(" +
                                        JSONObject.quote(callbackId) + ")", null
                                )
                            }
                        }
                    }
                    outcome.onSuccess { reply ->
                        val messageId = ChatEngine.lastSavedReplyId()
                        mainHandler.post {
                            if (!activityResumed && !messageId.isNullOrBlank()) {
                                Notifier.thought(this@MainActivity, reply, messageId)
                            }
                            if (::web.isInitialized) web.evaluateJavascript(
                                "window.onNativeChatResult && window.onNativeChatResult(" +
                                    JSONObject.quote(callbackId) + "," + JSONObject.quote(reply) + ",null)", null
                            )
                        }
                    }
                    outcome.onFailure { error ->
                        val failure = error as? ChatEngine.ModelRequestFailure
                        val kind = failure?.failureKind ?: "unexpected"
                        scheduleRetryIfNeeded(kind)
                        mainHandler.post {
                            if (::web.isInitialized) web.evaluateJavascript(
                                "window.onNativeChatError && window.onNativeChatError(" +
                                    JSONObject.quote(callbackId) + "," + errorPayload(kind, error.message.orEmpty()) + ")",
                                null
                            )
                        }
                    }
                    mainHandler.post { pushQueueState() }
                }
                "OK"
            } catch (e: Exception) {
                "ERROR: " + (e.message ?: "chat could not be queued")
            }
        }
        @JavascriptInterface
        fun hasPostNotificationsPermission(): Boolean = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        @JavascriptInterface
        fun requestPostNotificationsPermission(): String {
            return try { requestNotificationPermission(); "OK" }
            catch (e: Exception) { "ERROR: " + (e.message ?: "permission request failed") }
        }

        @JavascriptInterface
        fun exactAlarmAccessState(): String = JSONObject()
            .put("supported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            .put("granted", AlarmScheduler.exactAlarmAccessGranted(this@MainActivity))
            .put("notifications_enabled", androidx.core.app.NotificationManagerCompat
                .from(this@MainActivity).areNotificationsEnabled())
            .toString()

        @JavascriptInterface
        fun requestExactAlarmAccess(): String {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !AlarmScheduler.exactAlarmAccessGranted(this@MainActivity)) {
                    startActivity(Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:$packageName")
                    ))
                }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "exact alarm settings unavailable") }
        }

        @JavascriptInterface
        fun read(path: String): String = when (path.replace('\\', '/').trimStart('/')) {
            "core/config.json" -> readPublicRuntimeConfig()
            "core/secrets.enc.json" -> ""
            else -> FileManager.read(filesDir, path)
        }

        @JavascriptInterface
        fun readLastEvents(filter: String, limit: Int): String =
            FileManager.readLastEvents(filesDir, filter, limit).toString()

        /**
         * One bridge crossing for the visible chat: bounded L0 tail, tombstones and receipts.
         * Mark all visible Ruri messages read in a single receipts write, never one JNI call and
         * one JSON rewrite per bubble.
         */
        @JavascriptInterface
        fun readChatSnapshot(): String {
            return try {
                val items = FileManager.readLastEvents(filesDir, "message", 100)
                val deleted = Tombstone.ids(filesDir)
                val receipts = JSONObject(Receipts.export(filesDir))
                val visible = JSONArray()
                val toMarkRead = ArrayList<String>()
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val event = item.optJSONObject("event") ?: continue
                    val id = event.optString("id").ifBlank { item.optString("id") }
                    if (id.isNotBlank() && id in deleted) continue
                    visible.put(item)
                    if (event.optString("who") == "ruri" && id.isNotBlank() &&
                        receipts.optJSONObject(id)?.optBoolean("read_by_commander", false) != true) {
                        toMarkRead.add(id)
                    }
                }
                if (toMarkRead.isNotEmpty()) {
                    Receipts.readByCommanderMany(filesDir, toMarkRead)
                    val now = System.currentTimeMillis()
                    for (id in toMarkRead) {
                        val receipt = receipts.optJSONObject(id) ?: JSONObject()
                        receipt.put("read_by_commander", true).put("updated_at", now)
                        receipts.put(id, receipt)
                    }
                }
                JSONObject().put("events", visible).put("receipts", receipts).toString()
            } catch (e: Exception) {
                android.util.Log.e("Ruri", "Chat snapshot failed", e)
                JSONObject().put("events", JSONArray()).put("receipts", JSONObject()).toString()
            }
        }

        @JavascriptInterface
        fun readLastLines(path: String, limit: Int): String =
            JSONArray(FileManager.readLastLines(filesDir, path, maxLines = limit.coerceIn(1, 1000))).toString()

        @JavascriptInterface
        fun readMemoryLayer(layer: String): String = when (layer) {
            "L0" -> JSONArray(FileManager.readLastLines(filesDir, "memory/L0_raw.jsonl", maxLines = 100).map {
                runCatching { JSONObject(it) }.getOrNull() ?: JSONObject()
            }).toString()
            "L1" -> FileManager.read(filesDir, "memory/L1_facts.json")
            "L2" -> FileManager.read(filesDir, "memory/L2_diary.json")
            "L3" -> FileManager.read(filesDir, "memory/L3_summary.json")
            "L4" -> FileManager.read(filesDir, "memory/L4_state.json")
            "EMO" -> FileManager.read(filesDir, "memory/emotions.json")
            "SELF" -> FileManager.read(filesDir, "memory/self_model.json")
            else -> "{}"
        }

        @JavascriptInterface
        fun readReceipts(): String = Receipts.export(filesDir)

        @JavascriptInterface
        fun markReadByCommander(id: String): String {
            Receipts.readByCommander(filesDir, id)
            return "OK"
        }

        @JavascriptInterface
        fun deleteMessage(id: String): String {
            return try {
                require(id.isNotBlank() && id.length <= 200) { "Invalid message id" }
                Tombstone.add(filesDir, id)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "delete failed") }
        }

        @JavascriptInterface
        fun isMessageDeleted(id: String): Boolean = Tombstone.isDeleted(filesDir, id)

        @JavascriptInterface
        fun quotaSummary(): String {
            return runCatching {
                if (!Route.hasKey(filesDir)) return@runCatching "Ключ Routeway не задан"
                val state = CommanderReplyQueue.status(filesDir)
                when {
                    state.optInt("pending", 0) == 0 -> Route.modelLabel(filesDir)
                    state.optBoolean("manual_retry", false) ->
                        Route.modelLabel(filesDir) + " · " + RetryPolicy.label(state.optString("last_error_kind"))
                    else -> Route.modelLabel(filesDir) + " · ждёт повтора"
                }
            }.getOrDefault(Route.modelLabel(filesDir))
        }

        @JavascriptInterface
        fun readAutomaticBackupStatus(): String = LocalBackupManager.status(filesDir).toString()

        @JavascriptInterface
        fun createAutomaticBackupNow(): String {
            return try {
                JSONObject().put("created", true)
                    .put("file", LocalBackupManager.createSnapshot(filesDir).name).toString()
            } catch (e: Exception) { "ERROR: " + (e.message ?: "backup failed") }
        }

        @JavascriptInterface
        fun verifyAutomaticBackup(fileName: String): String {
            val safeName = fileName.takeIf { it.matches(Regex("ruri_auto_[0-9]{8}_[0-9]{6}_[0-9]+\\.zip")) }
                ?: return JSONObject().put("valid", false).put("error", "Invalid backup name").toString()
            val result = LocalBackupManager.verify(File(File(filesDir, "backup/automatic"), safeName))
            return JSONObject().put("valid", result.valid).put("error", result.error)
                .put("files", result.files.size).toString()
        }

        @JavascriptInterface
        fun restoreAutomaticBackup(fileName: String): String {
            return try { LocalBackupManager.restore(filesDir, fileName).toString() }
            catch (e: Exception) { "ERROR: " + (e.message ?: "restore failed") }
        }

        @JavascriptInterface
        fun write(path: String, content: String): String {
            return try {
                val normalized = path.replace('\\', '/').trimStart('/')
                // Only her own identity files may be written from the interface. Both are
                // self-description, never episodic memory, and each write is auditable.
                require(normalized in selfDescribingPaths) {
                    "Only identity files may be written through the generic WebView bridge"
                }
                val incoming = JSONObject(content)
                val previous = runCatching { JSONObject(FileManager.read(filesDir, normalized)) }
                    .getOrElse { JSONObject() }
                // Keep a recoverable copy before overwriting her self-description.
                runCatching { LocalBackupManager.createSnapshot(filesDir) }
                FileManager.write(filesDir, normalized, incoming.toString(2))
                runCatching {
                    FileManager.appendEvent(filesDir, JSONObject()
                        .put("type", "self_description_changed")
                        .put("source", "commander_ui")
                        .put("path", normalized)
                        .put("changed_keys", changedKeys(previous, incoming))
                        .put("ts", System.currentTimeMillis()))
                }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "write failed") }
        }

        /** Keys whose value actually changed, so L0 records a diff without storing prose. */
        private fun changedKeys(before: JSONObject, after: JSONObject): JSONArray {
            val changed = JSONArray()
            val keys = after.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (before.opt(key)?.toString() != after.opt(key)?.toString()) changed.put(key)
            }
            return changed
        }

        @JavascriptInterface
        fun markOnboardingDone(): String {
            return try {
                FileManager.updateL4State(filesDir) { it.put("onboarding_done", true) }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "onboarding update failed") }
        }

        @JavascriptInterface
        fun readPublicRuntimeConfig(): String {
            return try { SecretStore.readPublicRuntimeConfig(filesDir) }
            catch (e: Exception) { android.util.Log.e("Ruri", "Cannot read public runtime config", e); "{}" }
        }

        @JavascriptInterface
        fun saveRuntimeConfig(content: String): String {
            return try { SecretStore.saveRuntimeConfig(filesDir, content); "OK" }
            catch (e: Exception) { "ERROR: " + (e.message ?: "config save failed") }
        }

        @JavascriptInterface
        fun appendEvent(eventJson: String): String {
            return try {
                val event = JSONObject(eventJson)
                require(event.optString("type") == "message" && event.optString("who") == "commander") {
                    "The WebView may append Commander messages only"
                }
                require(event.optString("text").isNotBlank()) { "Message text is empty" }
                require(event.optString("id").matches(Regex("[A-Za-z0-9_-]{1,200}"))) {
                    "Invalid Commander message id"
                }
                val saved = JSONObject(FileManager.appendEvent(filesDir, event))
                val messageId = saved.optString("id")
                runCatching { CommanderReplyQueue.enqueue(filesDir, messageId) }
                runCatching { Receipts.delivered(filesDir, messageId) }
                runCatching { OfflineQueue.markPending(filesDir, messageId) }
                mainHandler.post { pushQueueState() }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "event append failed") }
        }

        @JavascriptInterface
        fun list(path: String): String = FileManager.list(filesDir, path)

        @JavascriptInterface
        fun exists(path: String): Boolean = FileManager.exists(filesDir, path)

        @JavascriptInterface
        fun markCommanderSeen(): String {
            return try {
                val latestReply = FileManager.readLastLines(
                    filesDir, "memory/L0_raw.jsonl", maxLines = 500
                ).asReversed().asSequence()
                    .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                    .firstOrNull { it.optString("type") == "message" && it.optString("who") == "ruri" }
                val id = latestReply?.optString("id").orEmpty()
                if (id.isNotBlank()) Receipts.readByCommander(filesDir, id)
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "receipt update failed") }
        }

        @JavascriptInterface
        fun openNotificationAccessSettings(): String {
            return try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "settings unavailable") }
        }

        @JavascriptInterface
        fun hasUsageAccess(): Boolean = UsageAccessSensor.hasAccess(this@MainActivity)

        /** True when Android is allowed to keep her background work alive. */
        @JavascriptInterface
        fun isIgnoringBatteryOptimizations(): Boolean {
            val manager = getSystemService(android.os.PowerManager::class.java) ?: return false
            return manager.isIgnoringBatteryOptimizations(packageName)
        }

        @JavascriptInterface
        fun requestIgnoreBatteryOptimizations(): String {
            return try {
                if (isIgnoringBatteryOptimizations()) return "OK"
                startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                ))
                "OK"
            } catch (e: Exception) {
                // Some vendors hide the direct dialog; fall back to the battery-usage screen.
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.onFailure { return "ERROR: " + (it.message ?: "settings unavailable") }
                "OK"
            }
        }

        @JavascriptInterface
        fun openUsageAccessSettings(): String {
            return try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "usage access settings unavailable") }
        }

        @JavascriptInterface
        fun openUrl(url: String): String {
            return try {
                val uri = Uri.parse(url)
                if (uri.scheme != "https" && uri.scheme != "http") return "ERROR: unsupported URL"
                startActivity(Intent(Intent.ACTION_VIEW, uri))
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "cannot open link") }
        }

        @JavascriptInterface
        fun importArchive(json: String): String {
            return try {
                val archive = JSONObject(json)
                // An archive that does not carry the journal must never be imported: restore
                // deletes live memory files that the archive lacks, so "no L0 in the archive"
                // would have meant "delete the journal".
                require(archive.has("memory/L0_raw.jsonl")) {
                    "В архиве нет журнала L0 — такой архив не принимается"
                }
                LocalBackupManager.createSnapshot(filesDir)
                val allowedRoots = listOf("core/", "memory/")
                val keys = archive.keys()
                while (keys.hasNext()) {
                    val path = keys.next()
                    val value = archive.opt(path)
                    if (value !is String) continue
                    if (path == "core/secrets.enc.json") continue
                    if (!allowedRoots.any { path.startsWith(it) }) continue
                    when (path) {
                        "memory/L0_raw.jsonl" -> FileManager.replaceL0FromArchive(filesDir, value)
                        "core/config.json" -> SecretStore.saveRuntimeConfig(filesDir, value)
                        else -> FileManager.write(filesDir, path, value)
                    }
                }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "invalid archive") }
        }

        @JavascriptInterface
        fun exportArchive(json: String): String {
            return try {
                // Must live under the path FileProvider actually publishes
                // (res/xml/filepaths.xml: files-path backup/exports/). Writing to cacheDir made
                // getUriForFile throw, so memory export failed on every attempt.
                val directory = File(filesDir, "backup/exports")
                if (!directory.exists()) directory.mkdirs()
                val archive = File(directory, "ruri_backup_" + System.currentTimeMillis() + ".json")
                archive.writeText(json, Charsets.UTF_8)
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", archive)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(contentResolver, "Архив Рури", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runOnUiThread {
                    try { startActivity(Intent.createChooser(intent, "Сохранить архив Рури")) }
                    catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "Не удалось открыть экспорт", Toast.LENGTH_LONG).show()
                    }
                }
                "OK"
            } catch (e: Exception) { "ERROR: " + (e.message ?: "export failed") }
        }
    }
}
