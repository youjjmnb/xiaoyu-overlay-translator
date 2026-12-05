package com.gameocr.app.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 小鱼 fast14：整页翻译的持久历史（挖矿报告第 3 优先缺口）。
 *
 * 与 [LogRepository] 分工：日志是内存调试流、App 重启清空；这里是给用户回看的
 * 翻译记录，落盘保存最近 [MAX_ENTRIES] 条整页翻译（只存文本，不存截图）。
 * 由 CaptureService 在每次整页翻译完成后写入，主页「工具 → 翻译历史」查看。
 */
@Singleton
class TranslationHistoryRepository @Inject constructor(
    @ApplicationContext context: Context,
) {
    @Serializable
    data class Entry(
        val id: Long,
        val timestamp: Long,
        val sourceLang: String,
        val targetLang: String,
        val engineName: String,
        val sourceText: String,
        val translatedText: String,
    )

    private val file = File(context.filesDir, FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    @Volatile
    private var loaded = false
    private var idCounter = 0L

    init {
        scope.launch { ensureLoaded() }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            val stored = runCatching {
                if (file.exists()) {
                    json.decodeFromString<List<Entry>>(file.readText(Charsets.UTF_8))
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())
            _entries.value = stored.sortedByDescending { it.timestamp }.take(MAX_ENTRIES)
            loaded = true
        }
    }

    /** 记录一次完成的整页翻译；与最新一条原文完全相同则跳过（循环翻译同帧去重）。 */
    suspend fun record(
        sourceLang: String,
        targetLang: String,
        engineName: String,
        sourceText: String,
        translatedText: String,
    ) {
        val src = sourceText.trim()
        val dst = translatedText.trim()
        if (src.isEmpty() || dst.isEmpty()) return
        ensureLoaded()
        mutex.withLock {
            val newest = _entries.value.firstOrNull()
            if (newest != null &&
                newest.sourceText == src &&
                newest.targetLang == targetLang &&
                newest.engineName == engineName
            ) {
                return
            }
            val now = System.currentTimeMillis()
            val entry = Entry(
                id = now * 1000 + (idCounter++ % 1000),
                timestamp = now,
                sourceLang = sourceLang,
                targetLang = targetLang,
                engineName = engineName,
                sourceText = src.take(MAX_TEXT_CHARS),
                translatedText = dst.take(MAX_TEXT_CHARS),
            )
            _entries.value = (listOf(entry) + _entries.value).take(MAX_ENTRIES)
            persistLocked()
        }
    }

    suspend fun delete(id: Long) {
        ensureLoaded()
        mutex.withLock {
            _entries.value = _entries.value.filterNot { it.id == id }
            persistLocked()
        }
    }

    suspend fun clear() {
        ensureLoaded()
        mutex.withLock {
            _entries.value = emptyList()
            persistLocked()
        }
    }

    private suspend fun persistLocked() {
        val snapshot = _entries.value
        withContext(Dispatchers.IO) {
            runCatching {
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(json.encodeToString(snapshot), Charsets.UTF_8)
                tmp.renameTo(file)
            }
        }
    }

    companion object {
        private const val FILE_NAME = "translation_history.json"
        const val MAX_ENTRIES = 200
        private const val MAX_TEXT_CHARS = 6000
    }
}
