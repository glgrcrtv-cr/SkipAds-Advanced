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
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.vindroid.skipads.Constants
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

        val root = rootInActiveWindow ?: event.source ?: return
        val className = event.className?.toString().orEmpty()
        lastScanByPackage[pkgName] = now

        serviceScope.launch {
            val found = scanAndExecute(root, pkgName, className)
            if (!found && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                repeat(settings.maxRetries.coerceIn(1, 15)) {
                    delay(settings.retryDelayMs.coerceIn(80L, 600L))
                    if (System.currentTimeMillis() - (lastActionByPackage[pkgName] ?: 0L) < settings.cooldownMs) {
                        return@launch
                    }
                    val retryRoot = rootInActiveWindow ?: return@launch
                    if (scanAndExecute(retryRoot, pkgName, className)) {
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
            scanAndExecute(root, pkgName, className)
        }
    }

    private fun scanAndExecute(root: AccessibilityNodeInfo, pkgName: String, className: String): Boolean {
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
                    val engineUsed = executeAction(node, match.action)
                    Log.d(TAG, "match pkg=$pkgName text=\"$candidate\" action=${match.action} source=${match.source} engine=$engineUsed")
                    if (engineUsed != null) {
                        lastActionByPackage[pkgName] = System.currentTimeMillis()
                        repository.recordSkipEvent(
                            packageName = pkgName,
                            matchedText = candidate,
                            ruleSource = match.source,
                            action = match.action,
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
        Log.v(TAG, "scan pkg=$pkgName inspected=$inspected texts=$candidates left=${queue.size}")
        return false
    }

    private fun executeAction(node: AccessibilityNodeInfo, action: SkipAction): String? {
        val settings = repository.settings.value
        val preferShizuku = settings.touchMode == TouchEngineMode.SHIZUKU ||
            (settings.touchMode == TouchEngineMode.AUTO && ShizukuController.isReady())
        val allowAccessibilityFallback = settings.touchMode != TouchEngineMode.SHIZUKU

        return when (action) {
            SkipAction.BACK -> {
                if (performGlobalAction(GLOBAL_ACTION_BACK)) "Accesibilidad (Atrás)" else null
            }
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
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val centerX = rect.exactCenterX()
                val centerY = rect.exactCenterY()

                if (preferShizuku && !rect.isEmpty && ShizukuController.injectTap(centerX, centerY)) {
                    return "Shizuku Binder"
                }
                if (!allowAccessibilityFallback) return null

                // Try native node click up to 4 parent levels first
                var current: AccessibilityNodeInfo? = node
                repeat(4) {
                    val target = current ?: return@repeat
                    if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return "Accesibilidad"
                    }
                    current = target.parent
                }

                // Fallback to coordinate gesture dispatch
                if (!rect.isEmpty && dispatchTapGesture(centerX, centerY, settings.gestureDurationMs)) {
                    "Accesibilidad (Gesto)"
                } else {
                    null
                }
            }
        }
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
    }
}
