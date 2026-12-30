package com.vindroid.skipads.data.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Live trace of the close-ad tap sequence only (not the whole scan): which label was found,
 * which menu candidates were accepted or rejected, what appeared after every tap, where each
 * tap landed and how the sequence ended. Shown in Settings and optionally as a floating overlay.
 */
object CloseLog {
    private const val MAX_LINES = 250
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun add(message: String) {
        val line = synchronized(clock) { clock.format(Date()) } + " " + message
        _lines.value = (_lines.value + line).takeLast(MAX_LINES)
    }

    fun clear() {
        _lines.value = emptyList()
    }

    fun text(): String = _lines.value.joinToString("\n")
}
