package com.alexaplayer.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object ErrorLog {
    private const val MAX_ENTRIES = 200
    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()
    @Volatile private var file: File? = null

    fun init(context: Context) {
        val f = File(context.applicationContext.filesDir, "alexa_error_log.txt")
        file = f
        runCatching {
            if (f.exists()) {
                _entries.value = f.readLines().takeLast(MAX_ENTRIES)
            }
        }
    }

    fun log(tag: String, message: String, throwable: Throwable? = null) {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        val detail = buildString {
            append("[$ts][$tag] ").append(message)
            val t = throwable ?: return@buildString
            append(" :: ").append(t::class.java.simpleName).append(": ").append(t.message.orEmpty())
        }
        val updated = (_entries.value + detail).takeLast(MAX_ENTRIES)
        _entries.value = updated
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(updated.joinToString("\n"))
        }
    }

    fun clear() {
        _entries.value = emptyList()
        runCatching { file?.delete() }
    }

    fun dump(): String = _entries.value.joinToString("\n").ifBlank { "No errors logged." }
}
