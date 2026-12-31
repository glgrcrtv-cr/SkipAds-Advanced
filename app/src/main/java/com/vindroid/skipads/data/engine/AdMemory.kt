package com.vindroid.skipads.data.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Memory of every ad that was skipped successfully, one entry per package and advertiser.
 * Kept in RAM (loaded once from files/ad_memory.json) and written back in the background.
 * The recorded height of the whole post lets the next occurrence of the same ad be covered
 * and scrolled past as soon as its header shows up, before the media is laid out.
 */
object AdMemory {
    private const val MAX_ENTRIES = 500
    private const val FILE_NAME = "ad_memory.json"

    data class Entry(
        val key: String,
        val pkg: String,
        val advertiser: String,
        var via: String,
        var fullHeight: Int,
        var steps: Int,
        var hits: Int,
        val firstSeen: Long,
        var lastSeen: Long,
        var avgMs: Long
    )

    private val map = ConcurrentHashMap<String, Entry>()
    private var file: File? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var saveJob: Job? = null
    private val _size = MutableStateFlow(0)
    val size: StateFlow<Int> = _size

    fun key(pkg: String, advertiser: String): String? =
        if (advertiser.isBlank()) null else "$pkg|${advertiser.lowercase()}"

    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, FILE_NAME)
        file = f
        if (!f.exists()) return
        runCatching {
            val arr = JSONObject(f.readText()).getJSONArray("entries")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val e = Entry(
                    key = o.getString("key"),
                    pkg = o.getString("pkg"),
                    advertiser = o.getString("advertiser"),
                    via = o.optString("via"),
                    fullHeight = o.optInt("fullHeight"),
                    steps = o.optInt("steps"),
                    hits = o.optInt("hits", 1),
                    firstSeen = o.optLong("firstSeen"),
                    lastSeen = o.optLong("lastSeen"),
                    avgMs = o.optLong("avgMs")
                )
                map[e.key] = e
            }
        }
        _size.value = map.size
    }

    fun get(key: String?): Entry? = if (key == null) null else map[key]

    fun record(pkg: String, advertiser: String, via: String, fullHeight: Int, steps: Int, elapsedMs: Long) {
        val k = key(pkg, advertiser) ?: return
        val now = System.currentTimeMillis()
        val e = map[k]
        if (e == null) {
            map[k] = Entry(k, pkg, advertiser.lowercase(), via, fullHeight, steps, 1, now, now, elapsedMs)
        } else {
            e.avgMs = (e.avgMs * e.hits + elapsedMs) / (e.hits + 1)
            e.hits += 1
            e.lastSeen = now
            e.via = via
            if (fullHeight > 0) e.fullHeight = fullHeight
            if (steps > 0) e.steps = steps
        }
        if (map.size > MAX_ENTRIES) {
            map.values.minByOrNull { it.lastSeen }?.let { map.remove(it.key) }
        }
        _size.value = map.size
        scheduleSave()
    }

    fun json(): String = JSONObject().apply {
        put("version", 1)
        put("entries", JSONArray().also { arr ->
            map.values.sortedByDescending { it.lastSeen }.forEach { e ->
                arr.put(JSONObject().apply {
                    put("key", e.key); put("pkg", e.pkg); put("advertiser", e.advertiser)
                    put("via", e.via); put("fullHeight", e.fullHeight); put("steps", e.steps)
                    put("hits", e.hits); put("firstSeen", e.firstSeen); put("lastSeen", e.lastSeen)
                    put("avgMs", e.avgMs)
                })
            }
        })
    }.toString(2)

    fun clear() {
        map.clear()
        _size.value = 0
        scheduleSave()
    }

    private fun scheduleSave() {
        val f = file ?: return
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(1_500L)
            runCatching {
                val tmp = File(f.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(json())
                if (!tmp.renameTo(f)) { f.writeText(json()); tmp.delete() }
            }
        }
    }
}
