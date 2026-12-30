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
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.vindroid.skipads.Constants
import com.vindroid.skipads.data.engine.AdCloseSequence
import com.vindroid.skipads.data.engine.RuleRepository
import com.vindroid.skipads.data.model.SkipAction
import com.vindroid.skipads.data.model.TouchEngineMode
import com.vindroid.skipads.data.shizuku.ShizukuController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
        ShizukuController.registerListeners()

        val filter = IntentFilter(Constants.ACTION_RULE_UPDATE)
        ContextCompat.registerReceiver(this, ruleReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        updateServiceConfiguration()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::repository.isInitialized) return
        val pkgName = event.packageName?.toString()?.lowercase().orEmpty()
        if (pkgName.isEmpty() || pkgName == packageName) return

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
            val candidate = when {
                text.isNotEmpty() -> text
                desc.isNotEmpty() -> desc
                else -> ""
            }

            if (candidate.length in 2..120) {
                candidates++
                val match = repository.evaluateCandidate(candidate, pkgName, className)
                if (match.matched) {
                    val (engineUsed, effectiveAction) = performMatchedAction(node, match.action, pkgName)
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
    private suspend fun performMatchedAction(
        label: AccessibilityNodeInfo,
        action: SkipAction,
        pkgName: String
    ): Pair<String?, SkipAction> {
        val settings = repository.settings.value
        if (SystemClock.uptimeMillis() < (sequenceQuietUntil[pkgName] ?: 0L)) return null to action
        if ((action == SkipAction.CLOSE_AD || action == SkipAction.SCROLL_NEXT) && settings.closeSequenceEnabled) {
            val taps = runCloseSequence(label, pkgName)
            if (taps > 0) {
                // The "Publicidad" label can linger on the "anuncio oculto" placeholder: stay quiet a while.
                sequenceQuietUntil[pkgName] = SystemClock.uptimeMillis() + 3_500L
                return "Secuencia ($taps toques)" to SkipAction.CLOSE_AD
            }
        }
        val fallback = if (action == SkipAction.CLOSE_AD) SkipAction.SCROLL_NEXT else action
        return executeAction(label, fallback) to fallback
    }

    /** Returns the number of taps performed, or 0 when the ad could not be closed. */
    private suspend fun runCloseSequence(label: AccessibilityNodeInfo, pkgName: String): Int {
        val menu = findMenuButton(label)
        if (menu == null) {
            Log.d(TAG, "close: no overflow menu near the ad label")
            return 0
        }
        // Only nodes that appear AFTER a tap are valid targets for the next step, so text that was
        // already in the feed ("Cerrar", "Listo", other posts' menus...) can never be tapped by mistake.
        var seen = labelledNodes(pkgName).map { it.key }.toHashSet()
        if (executeAction(menu, SkipAction.CLICK, nodeFirst = true) == null) {
            Log.d(TAG, "close: menu tap failed")
            return 0
        }
        Log.d(TAG, "close: menu tapped")

        val hide = awaitNew(pkgName, AdCloseSequence.HIDE, seen, AdCloseSequence.MENU_TIMEOUT_MS)
        if (hide == null) {
            // Back only when the tap really opened something; otherwise Back would leave the feed.
            if (labelledNodes(pkgName).any { it.key !in seen }) {
                Log.d(TAG, "close: hide option not found, closing menu")
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(150)
            } else {
                Log.d(TAG, "close: menu did not open")
            }
            return 0
        }
        seen = labelledNodes(pkgName).map { it.key }.toHashSet()
        if (executeAction(hide, SkipAction.CLICK, nodeFirst = true) == null) {
            Log.d(TAG, "close: hide tap failed")
            performGlobalAction(GLOBAL_ACTION_BACK)
            return 0
        }
        Log.d(TAG, "close: hide tapped")
        var taps = 2

        val reason = awaitNew(pkgName, AdCloseSequence.REASON, seen, AdCloseSequence.REASON_TIMEOUT_MS)
        if (reason != null) {
            seen = labelledNodes(pkgName).map { it.key }.toHashSet()
            if (executeAction(reason, SkipAction.CLICK, nodeFirst = true) != null) {
                taps++
                Log.d(TAG, "close: reason tapped")
                val confirm = awaitNew(pkgName, AdCloseSequence.CONFIRM, seen, AdCloseSequence.CONFIRM_TIMEOUT_MS)
                if (confirm != null && executeAction(confirm, SkipAction.CLICK, nodeFirst = true) != null) {
                    taps++
                    Log.d(TAG, "close: confirm tapped")
                }
            }
        }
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
        val labelY = labelRect.exactCenterY()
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
                    val distance = kotlin.math.abs(rect.exactCenterY() - labelY)
                    if (!rect.isEmpty && rect.exactCenterX() >= minX && distance <= maxDistance &&
                        distance < bestDistance && safeTapPoint(node) != null
                    ) {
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
        timeoutMs: Long
    ): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val fresh = labelledNodes(pkgName).filter { it.key !in seen }
            for (pattern in patterns) {
                fresh.firstOrNull { pattern.containsMatchIn(it.text) }?.let { return it.node }
            }
            delay(90)
        }
        return null
    }

    /** Visible labelled nodes of the app across its windows (popups and bottom sheets included). */
    private fun labelledNodes(pkgName: String): List<LabelledNode> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { roots.add(it) }
        windows?.forEach { window -> window.root?.let { roots.add(it) } }
        val result = ArrayList<LabelledNode>()
        val rect = Rect()
        for (root in roots) {
            if (root.packageName?.toString()?.lowercase() != pkgName) continue
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var inspected = 0
            while (queue.isNotEmpty() && inspected < AdCloseSequence.MAX_NODES_PER_SEARCH) {
                val node = queue.removeFirst()
                inspected++
                if (!node.isVisibleToUser) continue
                val text = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
                if (text.isNotEmpty() && text.length <= 80) {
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

                if (preferShizuku && ShizukuController.injectSwipe(startX, startY, startX, endY, settings.gestureDurationMs)) {
                    return "Shizuku Binder"
                }
                if (allowAccessibilityFallback && dispatchSwipeGesture(startX, startY, startX, endY, settings.gestureDurationMs)) {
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
                            return "Accesibilidad"
                        }
                        current = target.parent
                    }
                }

                val point = safeTapPoint(node) ?: return null
                if (preferShizuku && ShizukuController.injectTap(point.first, point.second)) {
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

    private fun dispatchSwipeGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 350L))
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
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
        serviceScope.cancel()
    }

    companion object {
        private const val TAG = "SkipAds.Service"
        private const val MAX_NODES_PER_SCAN = 2500
        private const val SCAN_BUDGET_NANOS = 150_000_000L
        private const val DEBUG_SCAN = false
    }
}
