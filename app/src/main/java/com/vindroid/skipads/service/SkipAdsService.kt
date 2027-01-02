package com.vindroid.skipads.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.graphics.Rect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import android.content.res.Configuration
import android.view.Display
import android.os.Build
import android.graphics.Bitmap
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import android.widget.TextView
import android.view.WindowManager
import android.view.Gravity
import android.graphics.PixelFormat
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.vindroid.skipads.Constants
import com.vindroid.skipads.data.engine.AdCloseSequence
import com.vindroid.skipads.data.engine.AdExtent
import com.vindroid.skipads.data.engine.AdMemory
import com.vindroid.skipads.data.engine.CloseLog
import com.vindroid.skipads.data.engine.RuleRepository
import com.vindroid.skipads.data.engine.SwipePlayer
import com.vindroid.skipads.data.model.SkipAction
import com.vindroid.skipads.data.model.TouchEngineMode
import com.vindroid.skipads.data.shizuku.ShizukuController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class SkipAdsService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var repository: RuleRepository

    private val lastActionByPackage = ConcurrentHashMap<String, Long>()
    private val lastScanByPackage = ConcurrentHashMap<String, Long>()
    private val pendingTrailingScan = ConcurrentHashMap<String, Boolean>()
    // One scan/action at a time per package: overlapping events used to match the same ad twice.
    private val busyPackages = ConcurrentHashMap<String, Boolean>()
    // Wakes the close sequence the moment the UI changes instead of polling on a timer.
    private val uiSignal = Channel<Unit>(Channel.CONFLATED)
    private val sequenceQuietUntil = ConcurrentHashMap<String, Long>()

    private val ruleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Constants.ACTION_RULE_UPDATE) {
                Log.d(TAG, "Rule update broadcast received")
                updateServiceConfiguration()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        repository = RuleRepository.getInstance(this)
        repository.setServiceConnected(true)
        AdMemory.init(applicationContext)
        ShizukuController.registerListeners()

        val filter = IntentFilter(Constants.ACTION_RULE_UPDATE)
        ContextCompat.registerReceiver(this, ruleReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        updateServiceConfiguration()
        startCloseLogOverlay()
    }

    private var overlayView: TextView? = null
    private var overlayJob: kotlinx.coroutines.Job? = null
    @Volatile private var tracing = false

    /** Floating, touch-through window with the last close-sequence lines, drawn over the app. */
    private fun startCloseLogOverlay() {
        serviceScope.launch(Dispatchers.Main) {
            repository.settings.map { it.closeLogOverlay }.distinctUntilChanged().collect { enabled ->
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                overlayJob?.cancel()
                overlayView?.let { runCatching { wm.removeView(it) } }
                overlayView = null
                if (!enabled) return@collect
                val view = TextView(this@SkipAdsService).apply {
                    setBackgroundColor(0xCC000000.toInt())
                    setTextColor(0xFFB9F6CA.toInt())
                    textSize = 9f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setPadding(8, 4, 8, 4)
                    maxLines = 16
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.BOTTOM or Gravity.START }
                runCatching { wm.addView(view, params) }.onSuccess { overlayView = view }
                overlayJob = launch {
                    CloseLog.lines.collect { lines ->
                        view.text = lines.takeLast(16).joinToString("\n") { it.substring(minOf(6, it.length)) }
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::repository.isInitialized) return
        val pkgName = event.packageName?.toString()?.lowercase().orEmpty()
        if (pkgName.isEmpty() || pkgName == packageName) return
        if (busyPackages.containsKey(pkgName)) uiSignal.trySend(Unit)

        val settings = repository.settings.value
        val now = System.currentTimeMillis()
        val lastScan = lastScanByPackage[pkgName] ?: 0L
        val lastAction = lastActionByPackage[pkgName] ?: 0L
        if (now - lastAction < settings.cooldownMs) {
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && now - lastScan < settings.retryDelayMs) {
            scheduleTrailingScan(pkgName, event.className?.toString().orEmpty(), settings.retryDelayMs)
            return
        }

        // Skip packages not managed unless global AdGuard/Regex rules exist
        if (!repository.hasGlobalFilterRules() && !repository.getManagedPackages().contains(pkgName)) {
            return
        }

        if (busyPackages.containsKey(pkgName)) return
        val root = rootInActiveWindow ?: event.source ?: return
        val className = event.className?.toString().orEmpty()
        lastScanByPackage[pkgName] = now

        serviceScope.launch {
            val found = guardedScan(root, pkgName, className)
            if (!found && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                repeat(settings.maxRetries.coerceIn(1, 15)) {
                    delay(settings.retryDelayMs.coerceIn(80L, 600L))
                    if (System.currentTimeMillis() - (lastActionByPackage[pkgName] ?: 0L) < settings.cooldownMs) {
                        return@launch
                    }
                    val retryRoot = rootInActiveWindow ?: return@launch
                    if (guardedScan(retryRoot, pkgName, className)) {
                        return@launch
                    }
                }
            }
        }
    }

    // The last content-changed event of a burst used to be dropped by the throttle, so an ad that
    // finished rendering inside the throttle window was never scanned. Re-scan once after the window.
    private fun scheduleTrailingScan(pkgName: String, className: String, delayMs: Long) {
        if (pendingTrailingScan.putIfAbsent(pkgName, true) != null) return
        serviceScope.launch {
            delay(delayMs.coerceIn(80L, 600L) + 40L)
            pendingTrailingScan.remove(pkgName)
            val settings = repository.settings.value
            if (System.currentTimeMillis() - (lastActionByPackage[pkgName] ?: 0L) < settings.cooldownMs) return@launch
            val root = rootInActiveWindow ?: return@launch
            if (root.packageName?.toString()?.lowercase() != pkgName) return@launch
            lastScanByPackage[pkgName] = System.currentTimeMillis()
            guardedScan(root, pkgName, className)
        }
    }

    private suspend fun guardedScan(root: AccessibilityNodeInfo, pkgName: String, className: String): Boolean {
        if (busyPackages.putIfAbsent(pkgName, true) != null) return false
        try {
            return scanAndExecute(root, pkgName, className)
        } finally {
            busyPackages.remove(pkgName)
        }
    }

    private suspend fun scanAndExecute(root: AccessibilityNodeInfo, pkgName: String, className: String): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var inspected = 0
        var candidates = 0
        val deadline = System.nanoTime() + SCAN_BUDGET_NANOS

        while (queue.isNotEmpty() && inspected < MAX_NODES_PER_SCAN && System.nanoTime() < deadline) {
            val node = queue.removeFirst()
            inspected++

            // Skip off-screen subtrees (e.g. the next/previous Reel in the pager) so only the
            // ad currently on screen can trigger an action.
            if (!node.isVisibleToUser) continue

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val isInput = node.className?.toString()?.endsWith("EditText") == true
            val candidate = when {
                isInput -> ""
                text.isNotEmpty() -> text
                desc.isNotEmpty() -> desc
                else -> ""
            }

            if (candidate.length in 2..120) {
                candidates++
                val match = repository.evaluateCandidate(candidate, pkgName, className)
                if (!match.matched) logNearMiss(node, candidate, pkgName)
                if (match.matched) {
                    tracing = true
                    CloseLog.add("=== ${pkgName.substringAfterLast('.')} \"${candidate.take(40)}\" accion=${match.action} regla=${match.source}")
                    val (engineUsed, effectiveAction) = try {
                        performMatchedAction(node, match.action, pkgName)
                    } finally {
                        tracing = false
                    }
                    CloseLog.add(if (engineUsed != null) "resultado: $effectiveAction via $engineUsed" else "resultado: SIN ACCION (cooldown, ajuste apagado o toque fallido)")
                    Log.d(TAG, "match pkg=$pkgName text=\"$candidate\" action=${match.action} source=${match.source} done=$effectiveAction engine=$engineUsed")
                    if (engineUsed != null) {
                        lastActionByPackage[pkgName] = System.currentTimeMillis()
                        repository.recordSkipEvent(
                            packageName = pkgName,
                            matchedText = candidate,
                            ruleSource = match.source,
                            action = effectiveAction,
                            engineUsed = engineUsed
                        )
                        return true
                    }
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                val child = node.getChild(i)
                if (child != null) queue.add(child)
            }
        }
        if (DEBUG_SCAN) Log.v(TAG, "scan pkg=$pkgName inspected=$inspected texts=$candidates left=${queue.size}")
        return false
    }

    /**
     * CLOSE_AD / SCROLL_NEXT matches first try the exact tap sequence that closes the ad
     * (menu -> "Ocultar anuncio" -> reason). If any step is missing the menu is dismissed and the
     * swipe is used as a fallback so the ad is still skipped.
     */
    private val cover by lazy { AdCover(this) }

    private suspend fun performMatchedAction(
        label: AccessibilityNodeInfo,
        action: SkipAction,
        pkgName: String
    ): Pair<String?, SkipAction> {
        val settings = repository.settings.value
        if (SystemClock.uptimeMillis() < (sequenceQuietUntil[pkgName] ?: 0L)) return null to action
        val t0 = SystemClock.uptimeMillis()
        val isAdAction = action == SkipAction.CLOSE_AD || action == SkipAction.SCROLL_NEXT
        lastAdvertiser = ""
        lastFullHeight = 0
        lastScroller = null
        val card = if (isAdAction) findAdCard(label) else null
        val advertiser = lastAdvertiser
        val fullHeight = lastFullHeight
        val scrollerNode = lastScroller
        if (isAdAction && card == null && cardPending) {
            CloseLog.add("esperando el cuerpo del anuncio")
            return null to action
        }
        if (isAdAction) {
            CloseLog.add(if (card != null) "tarjeta ${card.first.flattenToString()} lista ${card.second.flattenToString()}" else "tarjeta: sin lista desplazable (deslizo como antes)")
        }

        if (isAdAction && pkgName == YOUTUBE) logAncestors(label)

        var covered = false
        if (settings.adCoverEnabled && card != null) {
            val tCap = SystemClock.uptimeMillis()
            val (color, snapshot) = captureAd(card.first, pkgName)
            CloseLog.add("tiempo: captura ${SystemClock.uptimeMillis() - tCap}ms, desde detección ${SystemClock.uptimeMillis() - t0}ms")
            withContext(Dispatchers.Main) {
                cover.show(card.first, color, snapshot, settings.adCoverEffect)
                if (snapshot != null && settings.adCoverEffect == "fold") cover.fold(FOLD_MS)
            }
            covered = true
            // Let the compositor draw the cover before the list starts moving.
            if (settings.adCoverEffect != "solid") delay(COVER_LEAD_MS)
            CloseLog.add("cubierta ${settings.adCoverEffect} #${Integer.toHexString(color)} snapshot=${snapshot != null}")
        }
        var coverHandled = false
        try {
            // Never in YouTube: "Más opciones" opens "Mi centro de anuncios", which stays open and blocks the feed.
            if (isAdAction && settings.closeSequenceEnabled && pkgName != YOUTUBE) {
                val taps = runCloseSequence(label, pkgName)
                if (taps < 0) return null to action
                if (taps > 0) {
                    // The "Publicidad" label can linger on the "anuncio oculto" placeholder: stay quiet a while.
                    sequenceQuietUntil[pkgName] = SystemClock.uptimeMillis() + 3_500L
                    if (covered) {
                        coverHandled = true
                        serviceScope.launch { fadeCoverWhenGone(label) }
                    }
                    if (advertiser.isNotEmpty()) {
                        AdMemory.record(pkgName, advertiser, "sequence", fullHeight, taps, SystemClock.uptimeMillis() - t0)
                    }
                    return "Secuencia ($taps toques)" to SkipAction.CLOSE_AD
                }
            }
            val fallback = if (action == SkipAction.CLOSE_AD) SkipAction.SCROLL_NEXT else action
            if (settings.closeSequenceEnabled) CloseLog.add("respaldo: $fallback")
            if (fallback == SkipAction.SCROLL_NEXT && card != null) {
                val exact = scrollPastAd(card, covered, scrollerNode, t0)
                if (exact != null) {
                    coverHandled = true
                    // The tree can still show the old position for a moment: never jump twice.
                    sequenceQuietUntil[pkgName] = SystemClock.uptimeMillis() + SCROLL_QUIET_MS
                    if (advertiser.isNotEmpty()) {
                        AdMemory.record(pkgName, advertiser, "scroll", fullHeight, 0, SystemClock.uptimeMillis() - t0)
                        CloseLog.add("memoria: guardado '$advertiser' (${AdMemory.size.value} anuncios)")
                    }
                    return exact to fallback
                }
            }
            return executeAction(label, fallback) to fallback
        } finally {
            if (covered && !coverHandled) withContext(Dispatchers.Main) { cover.fadeOut() }
        }
    }

    /** Card = the direct child of the vertical list that holds the ad label; second = the list. */
    /** Set when the label is a header whose post body is not in the list yet: wait for the next scan. */
    private var cardPending = false

    private fun nodeHeight(n: AccessibilityNodeInfo): Int {
        val r = Rect()
        n.getBoundsInScreen(r)
        return r.height()
    }

    private fun hasText(root: AccessibilityNodeInfo, re: Regex): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 60) {
            val n = queue.removeFirst()
            seen++
            val t = n.text?.toString()?.trim().orEmpty()
            val d = n.contentDescription?.toString()?.trim().orEmpty()
            if ((t.isNotEmpty() && re.containsMatchIn(t)) || (d.isNotEmpty() && re.containsMatchIn(d))) return true
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return false
    }

    private var lastAdvertiser = ""
    private var lastFullHeight = 0
    private var lastScroller: AccessibilityNodeInfo? = null

    /** Name of the account behind an ad, read from the first plain text of its header or media label. */
    private fun advertiserOf(root: AccessibilityNodeInfo): String {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 40) {
            val n = queue.removeFirst()
            seen++
            for (raw in listOf(n.text, n.contentDescription)) {
                val t = raw?.toString()?.trim().orEmpty()
                if (t.isEmpty()) continue
                MEDIA_DESC_RE.find(t)?.let { return it.groupValues[1].trim().lowercase() }
                if (t.length in 2..40 && '•' !in t && !AD_LABEL_RE.containsMatchIn(t) && !SKIP_TEXT_RE.matches(t)) {
                    return t.lowercase()
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return ""
    }

    /**
     * Builds the whole-post span for a list item (see [AdExtent]). Null when only the header is in
     * the list and nothing is remembered about the advertiser yet.
     */
    private fun adExtent(list: AccessibilityNodeInfo, item: AccessibilityNodeInfo, scroller: Rect): Rect? {
        val nodes = ArrayList<AccessibilityNodeInfo>()
        for (i in 0 until list.childCount) list.getChild(i)?.let { nodes.add(it) }
        val idx = nodes.indexOfFirst { it == item }
        val own = Rect()
        item.getBoundsInScreen(own)
        if (idx < 0) return own
        val window = (idx - 1)..(idx + 1 + 5)
        val items = nodes.mapIndexed { i, n ->
            val r = Rect()
            n.getBoundsInScreen(r)
            if (i !in window) {
                AdExtent.Item(r.top, r.bottom)
            } else {
                val media = hasText(n, AD_MEDIA_RE)
                AdExtent.Item(
                    r.top, r.bottom,
                    header = !media && hasText(n, AD_LABEL_RE),
                    media = media,
                    footer = hasText(n, POST_FOOTER_RE)
                )
            }
        }
        val pkg = item.packageName?.toString().orEmpty()
        return when (val out = AdExtent.compute(items, idx, scroller.height(), rememberedFor(pkg, item))) {
            is AdExtent.Outcome.Pending -> null
            is AdExtent.Outcome.Remembered -> {
                lastAdvertiser = advertiserOf(item)
                lastFullHeight = out.bottom - out.top
                CloseLog.add("memoria: '$lastAdvertiser' conocido, altura ${lastFullHeight}px")
                Rect(own.left, out.top, own.right, out.bottom)
            }
            is AdExtent.Outcome.Found -> {
                lastAdvertiser = advertiserOf(nodes[out.start]).ifEmpty { advertiserOf(item) }
                lastFullHeight = out.bottom - out.top
                Rect(own.left, out.top, own.right, out.bottom)
            }
        }
    }

    private fun rememberedFor(pkg: String, item: AccessibilityNodeInfo): Int =
        AdMemory.get(AdMemory.key(pkg, advertiserOf(item)))?.fullHeight ?: 0

    /** Structure around the label, to calibrate YouTube from a real log. */
    private fun logAncestors(label: AccessibilityNodeInfo) {
        var node: AccessibilityNodeInfo? = label
        var i = 0
        while (node != null && i < 10) {
            val r = Rect()
            node.getBoundsInScreen(r)
            CloseLog.add("arbol $i ${node.className?.toString()?.substringAfterLast('.')} ${r.flattenToString()} s=${node.isScrollable} lista=${node.collectionInfo != null} hijos=${node.childCount}")
            node = node.parent
            i++
        }
    }

    private fun findAdCard(label: AccessibilityNodeInfo): Pair<Rect, Rect>? {
        cardPending = false
        val m = resources.displayMetrics
        var child = label
        var parent = label.parent
        var depth = 0
        while (parent != null && depth < 25) {
            // YouTube's inner feed is not always flagged scrollable; without it the "card" would be the whole list.
            val youtubeList = label.packageName?.toString() == YOUTUBE &&
                (parent.className?.contains("RecyclerView") == true || parent.collectionInfo != null)
            if (parent.isScrollable || youtubeList) {
                val scroller = Rect()
                parent.getBoundsInScreen(scroller)
                if (scroller.height() >= m.heightPixels * 0.5f && scroller.width() >= m.widthPixels * 0.9f) {
                    val card = adExtent(parent, child, scroller)
                    if (card == null) {
                        cardPending = true
                        return null
                    }
                    if (card.height() >= 100 && card.intersect(scroller)) {
                        if (label.packageName?.toString() == YOUTUBE) {
                            val l = Rect()
                            label.getBoundsInScreen(l)
                            val bottom = AdExtent.footerAdBottom(card.top, card.bottom, l.top, l.bottom, m.heightPixels)
                            if (bottom != null) {
                                // A container, not one item: the ad ends just under its footer label.
                                card.bottom = bottom
                                scroller.top = card.top
                            }
                        }
                        lastScroller = parent
                        return card to scroller
                    }
                }
            }
            child = parent
            parent = parent.parent
            depth++
        }
        return null
    }

    /**
     * Scrolls exactly the height of this ad (list top reaches the ad's bottom edge), holding still
     * before lifting so the list does not fling past it. Full-page cards (Reels) use a normal swipe.
     */
    private suspend fun scrollPastAd(
        card: Pair<Rect, Rect>,
        covered: Boolean,
        scrollerNode: AccessibilityNodeInfo?,
        t0: Long
    ): String? {
        val settings = repository.settings.value
        if (!settings.scrollSwipeEnabled) return null
        val (adRect, scroller) = card

        // Full page (Reels): the list's own "scroll forward" moves one page and cannot fling.
        if (adRect.height() >= scroller.height() * 0.9f && lastScroller?.packageName?.toString() != YOUTUBE &&
            scrollerNode?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true
        ) {
            if (covered) withContext(Dispatchers.Main) { cover.fadeOut() }
            CloseLog.add("scroll de página, total ${SystemClock.uptimeMillis() - t0}ms")
            return "Accesibilidad (página)"
        }

        val x = scroller.exactCenterX()
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val margin = 24f
        // The first `slop` pixels of a drag do not scroll the list, so they are added on top.
        var distance = (adRect.bottom - scroller.top + 6).toFloat().coerceIn(40f, scroller.height() * 0.85f)
        val startY = (scroller.top + distance + slop + margin).coerceAtMost(scroller.bottom - margin)
        distance = (startY - slop - (scroller.top + margin)).coerceAtMost(distance)
        val endY = startY - distance - slop
        val duration = SwipePlayer.EXACT_DURATION_MS
        val hold = SwipePlayer.EXACT_HOLD_MS
        CloseLog.add("scroll exacto dy=${distance.toInt()}px dur=${duration}ms hold=${hold}ms")
        if (covered) withContext(Dispatchers.Main) { cover.slideUpAndHide(startY - endY, duration) }

        val preferShizuku = settings.touchMode == TouchEngineMode.SHIZUKU ||
            (settings.touchMode == TouchEngineMode.AUTO && ShizukuController.isReady())
        if (preferShizuku && ShizukuController.injectSwipe(x, startY, x, endY, duration, SwipePlayer.EXACT_STEPS, hold)) {
            CloseLog.add("tiempo: total ${SystemClock.uptimeMillis() - t0}ms")
            return "Shizuku Binder (scroll exacto)"
        }
        if (settings.touchMode != TouchEngineMode.SHIZUKU && dispatchDragAndHold(x, startY, endY)) {
            return "Accesibilidad (scroll exacto)"
        }
        if (covered) withContext(Dispatchers.Main) { cover.fadeOut() }
        return null
    }

    private suspend fun fadeCoverWhenGone(label: AccessibilityNodeInfo) {
        val deadline = SystemClock.uptimeMillis() + 900L
        while (SystemClock.uptimeMillis() < deadline) {
            val gone = !runCatching { label.refresh() && label.isVisibleToUser }.getOrDefault(false)
            if (gone) break
            withTimeoutOrNull(30L) { uiSignal.receive() }
        }
        withContext(Dispatchers.Main) { cover.fadeOut() }
    }

    /**
     * One screenshot gives both the feed background colour (pixel next to the card) and a bitmap of
     * the card itself. Needs API 30+ and the screenshot capability; otherwise a theme-based colour
     * and no snapshot are returned and the overlay is a plain fill.
     */
    private suspend fun captureAd(card: Rect, pkgName: String): Pair<Int, Bitmap?> {
        val fallback = fallbackBackground(pkgName)
        if (Build.VERSION.SDK_INT < 30) return fallback to null
        val m = resources.displayMetrics
        if (card.height() >= m.heightPixels * 0.9f) return 0xFF000000.toInt() to null // full-page Reel
        return withTimeoutOrNull(150L) {
            suspendCancellableCoroutine<Pair<Int, Bitmap?>> { cont ->
                try {
                    takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val out = runCatching {
                                val hb = result.hardwareBuffer
                                val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                                hb.close()
                                if (soft == null) return@runCatching fallback to null
                                // Gap above / below the card shows the feed background.
                                val candidates = listOf(6 to card.top - 3, 6 to card.bottom + 3, 6 to card.top + 6)
                                val color = candidates.firstNotNullOfOrNull { (x, y) ->
                                    if (x in 0 until soft.width && y in 0 until soft.height) soft.getPixel(x, y) else null
                                } ?: fallback
                                val l = card.left.coerceIn(0, soft.width - 1)
                                val t = card.top.coerceIn(0, soft.height - 1)
                                val w = card.width().coerceAtMost(soft.width - l)
                                val h = card.height().coerceAtMost(soft.height - t)
                                val crop = if (w > 8 && h > 8) Bitmap.createBitmap(soft, l, t, w, h) else null
                                color to crop
                            }.getOrDefault(fallback to null)
                            if (cont.isActive) cont.resumeWith(Result.success(out))
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resumeWith(Result.success(fallback to null))
                        }
                    })
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWith(Result.success(fallback to null))
                }
            }
        } ?: (fallback to null)
    }

    private fun fallbackBackground(pkgName: String): Int {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return when {
            pkgName.contains("facebook") -> if (night) 0xFF18191A.toInt() else 0xFFF0F2F5.toInt()
            pkgName.contains("instagram") -> if (night) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            pkgName.contains("youtube") -> if (night) 0xFF0F0F0F.toInt() else 0xFFFFFFFF.toInt()
            else -> if (night) 0xFF202124.toInt() else 0xFFFFFFFF.toInt()
        }
    }

    private val nearMissSeen = ConcurrentHashMap<String, Long>()
    private val NEAR_MISS = Regex("(omitir|saltar|skip|anuncio|publicidad|patrocin|sponsor|promo)", RegexOption.IGNORE_CASE)

    /** Texts that look like ad controls but matched no rule: shows what to add to the patterns. */
    private fun logNearMiss(node: AccessibilityNodeInfo, candidate: String, pkgName: String) {
        if (!repository.settings.value.closeLogOverlay || !NEAR_MISS.containsMatchIn(candidate)) return
        val key = "$pkgName|$candidate"
        val now = SystemClock.uptimeMillis()
        if (now - (nearMissSeen[key] ?: 0L) < 4_000L) return
        if (nearMissSeen.size > 200) nearMissSeen.clear()
        nearMissSeen[key] = now
        CloseLog.add("? sin regla ${pkgName.substringAfterLast('.')} ${describe(node)}")
    }

    private fun hasFocusedInput(): Boolean {
        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 600) {
            val node = queue.removeFirst()
            inspected++
            if (!node.isVisibleToUser) continue
            if (node.className?.toString()?.endsWith("EditText") == true && node.isFocused) return true
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return false
    }

    private fun clog(message: String) {
        CloseLog.add(message)
        Log.d(TAG, "close: $message")
    }

    private fun describe(node: AccessibilityNodeInfo): String {
        val r = Rect()
        node.getBoundsInScreen(r)
        val label = (node.text ?: node.contentDescription)?.toString()?.take(40).orEmpty()
        val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
        val flags = (if (node.isClickable) "c" else "") + (if (node.isVisibleToUser) "v" else "")
        return "\"$label\" $cls[$flags] ${r.flattenToString()}"
    }

    /** Returns the number of taps performed, or 0 when the ad could not be closed. */
    private suspend fun runCloseSequence(label: AccessibilityNodeInfo, pkgName: String): Int {
        if (hasFocusedInput()) {
            clog("omitido: campo de busqueda enfocado (no es un anuncio real)")
            return -1
        }
        val m = resources.displayMetrics
        clog("--- inicio pkg=$pkgName pantalla=${m.widthPixels}x${m.heightPixels}")
        clog("etiqueta ${describe(label)}")
        val menu = findMenuButton(label)
        if (menu == null) {
            clog("FIN: sin boton de menu cerca de la etiqueta")
            return 0
        }
        // Only nodes that appear AFTER a tap are valid targets for the next step, so text that was
        // already in the feed ("Cerrar", "Listo", other posts' menus...) can never be tapped by mistake.
        clog("menu elegido ${describe(menu)}")
        val windowsBefore = windows?.size ?: 0
        var seen = labelledNodes(pkgName, AdCloseSequence.HIDE).map { it.key }.toHashSet()
        if (executeAction(menu, SkipAction.CLICK, nodeFirst = true) == null) {
            clog("menu tap failed")
            return 0
        }
        clog("menu tocado, esperando opciones nuevas...")

        val hide = awaitNew(pkgName, AdCloseSequence.HIDE, seen, AdCloseSequence.MENU_TIMEOUT_MS, "HIDE")
        if (hide == null) {
            // Back only when the tap really opened something; otherwise Back would leave the feed.
            if ((windows?.size ?: 0) > windowsBefore) {
                clog("hide option not found, closing menu")
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(150)
            } else {
                clog("menu did not open")
            }
            return 0
        }
        seen = labelledNodes(pkgName, AdCloseSequence.REASON + AdCloseSequence.CONFIRM).map { it.key }.toHashSet()
        if (executeAction(hide, SkipAction.CLICK, nodeFirst = true) == null) {
            clog("hide tap failed")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return 0
        }
        clog("HIDE tocado ${describe(hide)}")
        var taps = 2

        // After "Ocultar" some apps ask a reason first (Facebook), others go straight to a
        // "Cerrar" button (YouTube). Take whichever new control shows up first.
        val next = awaitNew(pkgName, AdCloseSequence.REASON + AdCloseSequence.CONFIRM, seen, AdCloseSequence.REASON_TIMEOUT_MS, "MOTIVO/CERRAR")
        if (next != null) {
            val nextText = (next.text ?: next.contentDescription)?.toString().orEmpty()
            val isReason = AdCloseSequence.REASON.any { it.containsMatchIn(nextText) }
            seen = labelledNodes(pkgName, AdCloseSequence.CONFIRM).map { it.key }.toHashSet()
            if (executeAction(next, SkipAction.CLICK, nodeFirst = true) != null) {
                taps++
                clog((if (isReason) "MOTIVO" else "CERRAR") + " tocado ${describe(next)}")
                if (isReason) {
                    val confirm = awaitNew(pkgName, AdCloseSequence.CONFIRM, seen, AdCloseSequence.CONFIRM_TIMEOUT_MS, "CONFIRMAR")
                    if (confirm != null && executeAction(confirm, SkipAction.CLICK, nodeFirst = true) != null) {
                        taps++
                        clog("CONFIRMAR tocado")
                    }
                }
            }
        }
        clog("FIN: $taps toques")
        return taps
    }

    /**
     * Overflow ("...") button of the ad that owns [label]. It must sit in the right part of the
     * screen and within a short vertical distance of the label, so another post's menu or a tab
     * bar entry is never chosen.
     */
    private fun findMenuButton(label: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val labelRect = Rect()
        label.getBoundsInScreen(labelRect)
        val metrics = resources.displayMetrics
        val maxDistance = metrics.heightPixels * 0.10f
        val minX = metrics.widthPixels * 0.55f
        var ancestor = label.parent
        var level = 0
        while (ancestor != null && level < AdCloseSequence.MAX_ANCESTOR_LEVELS) {
            var best: AccessibilityNodeInfo? = null
            var bestDistance = Float.MAX_VALUE
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(ancestor)
            var inspected = 0
            while (queue.isNotEmpty() && inspected < 400) {
                val node = queue.removeFirst()
                inspected++
                if (!node.isVisibleToUser) continue
                val text = (node.contentDescription ?: node.text)?.toString()?.trim().orEmpty()
                if (text.isNotEmpty() && text.length <= 60 && AdCloseSequence.MENU.containsMatchIn(text)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    // Gap between the button and the label box (0 when inside it, e.g. a full-screen Reel label).
                    val cy = rect.exactCenterY()
                    val distance = when {
                        cy < labelRect.top -> labelRect.top - cy
                        cy > labelRect.bottom -> cy - labelRect.bottom
                        else -> 0f
                    }
                    val ok = !rect.isEmpty && rect.exactCenterX() >= minX && distance <= maxDistance &&
                        safeTapPoint(node) != null
                    clog("candidato menu ${describe(node)} dist=${distance.toInt()} ${if (ok) "OK" else "descartado"}")
                    if (ok && distance < bestDistance) {
                        best = node
                        bestDistance = distance
                    }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
            if (best != null) return best
            ancestor = ancestor.parent
            level++
        }
        return null
    }

    private class LabelledNode(val node: AccessibilityNodeInfo, val text: String, val key: String)

    private suspend fun awaitNew(
        pkgName: String,
        patterns: List<Regex>,
        seen: Set<String>,
        timeoutMs: Long,
        step: String
    ): AccessibilityNodeInfo? {
        val start = SystemClock.uptimeMillis()
        val deadline = start + timeoutMs
        while (true) {
            val fresh = labelledNodes(pkgName, patterns).filter { it.key !in seen }
            for (pattern in patterns) {
                fresh.firstOrNull { pattern.containsMatchIn(it.text) }?.let {
                    clog("$step encontrado en ${SystemClock.uptimeMillis() - start}ms")
                    return it.node
                }
            }
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0) break
            // Wake on the next UI event; poll at most every 25 ms in case an event is missed.
            withTimeoutOrNull(minOf(25L, remaining)) { uiSignal.receive() }
        }
        clog("$step NO encontrado en ${timeoutMs}ms")
        clog("  ventanas: " + (windows?.joinToString { "${it.root?.packageName}/${it.type}" } ?: "ninguna"))
        labelledNodes(pkgName, null).take(20).forEach { clog("  visto: ${it.key}") }
        return null
    }

    /** Visible labelled nodes of the app across its windows (popups and bottom sheets included). */
    private fun labelledNodes(pkgName: String, only: List<Regex>? = null): List<LabelledNode> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        windows?.forEach { window -> window.root?.let { roots.add(it) } }
        val result = ArrayList<LabelledNode>()
        val rect = Rect()
        for (root in roots) {
            val rootPkg = root.packageName?.toString()?.lowercase().orEmpty()
            if (rootPkg == packageName || rootPkg == "com.android.systemui") continue
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var inspected = 0
            while (queue.isNotEmpty() && inspected < AdCloseSequence.MAX_NODES_PER_SEARCH) {
                val node = queue.removeFirst()
                inspected++
                if (!node.isVisibleToUser) continue
                val text = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
                // Bounds cost a Binder call per node, so they are read only for texts that can matter.
                if (text.isNotEmpty() && text.length <= 80 && (only == null || only.any { it.containsMatchIn(text) })) {
                    node.getBoundsInScreen(rect)
                    result.add(LabelledNode(node, text, "$text|${rect.flattenToString()}"))
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
            }
        }
        return result
    }

    private fun executeAction(node: AccessibilityNodeInfo, action: SkipAction, nodeFirst: Boolean = false): String? {
        val settings = repository.settings.value
        val preferShizuku = settings.touchMode == TouchEngineMode.SHIZUKU ||
            (settings.touchMode == TouchEngineMode.AUTO && ShizukuController.isReady())
        val allowAccessibilityFallback = settings.touchMode != TouchEngineMode.SHIZUKU

        return when (action) {
            SkipAction.BACK -> {
                if (performGlobalAction(GLOBAL_ACTION_BACK)) "Accesibilidad (Atrás)" else null
            }
            SkipAction.CLOSE_AD -> executeAction(node, SkipAction.SCROLL_NEXT)
            SkipAction.SCROLL_NEXT -> {
                if (!settings.scrollSwipeEnabled) return null
                val metrics = resources.displayMetrics
                val startX = metrics.widthPixels * 0.5f
                val startY = metrics.heightPixels * 0.76f
                val endY = metrics.heightPixels * 0.24f

                // Drag and rest, never a fling: a fling skips several posts.
                if (preferShizuku && ShizukuController.injectSwipe(
                        startX, startY, startX, endY,
                        SwipePlayer.EXACT_DURATION_MS, SwipePlayer.EXACT_STEPS, SwipePlayer.EXACT_HOLD_MS
                    )
                ) {
                    return "Shizuku Binder"
                }
                if (allowAccessibilityFallback && dispatchDragAndHold(startX, startY, endY)) {
                    return "Accesibilidad"
                }
                null
            }
            SkipAction.CLICK, SkipAction.DISMISS -> {
                // Exact tap: the node's own click action needs no coordinates, so it cannot land on the
                // status bar (which scrolls the feed to the top) or on a stale position.
                if (nodeFirst || !preferShizuku) {
                    var current: AccessibilityNodeInfo? = node
                    repeat(4) {
                        val target = current ?: return@repeat
                        if (target.isClickable && target.isVisibleToUser &&
                            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        ) {
                            if (tracing) clog("clic de nodo ok en ${describe(target)}")
                            return "Accesibilidad"
                        }
                        current = target.parent
                    }
                }

                val point = safeTapPoint(node)
                if (point == null) {
                    if (tracing) clog("toque cancelado: nodo fuera de zona segura ${describe(node)}")
                    return null
                }
                if (tracing) clog("toque por coordenadas (${point.first.toInt()},${point.second.toInt()}) shizuku=$preferShizuku")
                if (preferShizuku && ShizukuController.injectTap(point.first, point.second, 12L)) {
                    return "Shizuku Binder"
                }
                if (!allowAccessibilityFallback) return null
                if (dispatchTapGesture(point.first, point.second, settings.gestureDurationMs)) {
                    "Accesibilidad (Gesto)"
                } else {
                    null
                }
            }
        }
    }

    /**
     * Center of the part of [node] that is really on screen, away from the status bar and the
     * navigation bar. Returns null when the node is mostly clipped: a tap there would hit
     * something else (a tap on the status bar scrolls the feed to the top).
     */
    private fun safeTapPoint(node: AccessibilityNodeInfo): Pair<Float, Float>? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return null
        val metrics = resources.displayMetrics
        val clip = Rect(0, (metrics.heightPixels * 0.07f).toInt(), metrics.widthPixels, (metrics.heightPixels * 0.96f).toInt())
        val visible = Rect(rect)
        if (!visible.intersect(clip)) return null
        val full = rect.width().toLong() * rect.height()
        val part = visible.width().toLong() * visible.height()
        if (full <= 0 || part * 2 < full) return null
        return visible.exactCenterX() to visible.exactCenterY()
    }

    private fun dispatchTapGesture(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 250L))
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    /** Drag, then keep the finger down on the end point (continued stroke) so the list does not fling. */
    private fun dispatchDragAndHold(x: Float, startY: Float, endY: Float): Boolean {
        val drag = GestureDescription.StrokeDescription(
            Path().apply { moveTo(x, startY); lineTo(x, endY) }, 0L, 120L, true
        )
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                val rest = drag.continueStroke(
                    Path().apply { moveTo(x, endY); lineTo(x, endY + 1f) }, 0L, 150L, false
                )
                dispatchGesture(GestureDescription.Builder().addStroke(rest).build(), null, null)
            }
        }
        return dispatchGesture(GestureDescription.Builder().addStroke(drag).build(), callback, null)
    }

    private fun updateServiceConfiguration() {
        val info = serviceInfo ?: return
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        // When global AdGuard/Regex rules exist, listen to all apps; otherwise scope to managed packages.
        val managed = repository.getManagedPackages()
        info.packageNames = if (repository.hasGlobalFilterRules() || managed.isEmpty()) {
            null
        } else {
            managed.toTypedArray()
        }
        serviceInfo = info
    }

    override fun onInterrupt() {
        Log.d(TAG, "SkipAdsService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::repository.isInitialized) {
            repository.setServiceConnected(false)
        }
        runCatching { unregisterReceiver(ruleReceiver) }
        overlayView?.let { v -> runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } }
        overlayView = null
        runCatching { cover.hideNow() }
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "SkipAds.Service"
        private const val MAX_NODES_PER_SCAN = 2500
        private const val FOLD_MS = 300L
        private const val COVER_LEAD_MS = 16L
        private const val YOUTUBE = "com.google.android.youtube"
        private const val SCROLL_QUIET_MS = 700L
        private val MEDIA_DESC_RE = Regex(
            "^publicidad\\s+(?:foto|video|vídeo|reel|carrusel|photo)\\s+de\\s+(.+?)(?:,|$)",
            RegexOption.IGNORE_CASE
        )
        private val SKIP_TEXT_RE = Regex(
            "^(seguir|follow|siguiendo|following|más opciones|more options|menú.*|menu.*|me gusta|like)$",
            RegexOption.IGNORE_CASE
        )
        private val AD_MEDIA_RE = Regex("^publicidad\\s+(foto|video|vídeo|reel|carrusel|photo)\\b", RegexOption.IGNORE_CASE)
        private val AD_LABEL_RE = Regex("^(publicidad|patrocinado|sponsored)\\b", RegexOption.IGNORE_CASE)
        private val POST_FOOTER_RE = Regex(
            "^(me gusta|like|comentar|comment|compartir|share|guardar|save|enviar|send|" +
                "\\d[\\d.,\\s]*(me gusta|likes?|comentarios|comments?)|ver (todos|los)\\b.*)",
            RegexOption.IGNORE_CASE
        )
        private const val SCAN_BUDGET_NANOS = 150_000_000L
        private const val DEBUG_SCAN = false
    }
}
