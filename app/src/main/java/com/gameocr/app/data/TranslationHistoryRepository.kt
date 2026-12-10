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
import timber.log.Timber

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
    /** 已发出的最大条目 id（加载时以存量最大值为种），保证 id 单调不重复。 */
    private var lastIssuedId = 0L

    init {
        scope.launch { ensureLoaded() }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            val stored = withContext(Dispatchers.IO) {
                // 清理上次写入中断残留的 .tmp，避免它长期躺在 filesDir 里。
                runCatching { File(file.parentFile, "$FILE_NAME.tmp").delete() }
                if (!file.exists()) {
                    emptyList()
                } else {
                    runCatching {
                        json.decodeFromString<List<Entry>>(file.readText(Charsets.UTF_8))
                    }.getOrElse { error ->
                        // 解析失败绝不静默当空：先把损坏文件改名留底，再以空列表启动，
                        // 否则下一次 persist 会把用户全部历史无声覆盖掉。
                        Timber.w(error, "Translation history file corrupt; backing it up")
                        runCatching {
                            file.renameTo(
                                File(
                                    file.parentFile,
                                    "$FILE_NAME.corrupt-${System.currentTimeMillis()}",
                                )
                            )
                        }
                        emptyList()
                    }
                }
            }
            _entries.value = stored.sortedByDescending { it.timestamp }.take(MAX_ENTRIES)
            lastIssuedId = stored.maxOfOrNull { it.id } ?: 0L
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
            // id 单调递增：时钟回拨或进程重启（计数器归零）都不会与存量 id 撞车，
            // 删除按 id 过滤不会误删同 id 的另一条。
            val newId = maxOf(now * 1000, lastIssuedId + 1)
            lastIssuedId = newId
            val entry = Entry(
                id = newId,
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
                if (!tmp.renameTo(file)) {
                    // rename 失败不能静默：先删目标再重试一次，仍失败就记日志，
                    // 内存里的列表还在，下一次变更会再尝试落盘。
                    file.delete()
                    if (!tmp.renameTo(file)) {
                        Timber.w("Failed to persist translation history (rename failed)")
                        tmp.delete()
                    }
                }
            }.onFailure { error ->
                Timber.w(error, "Failed to persist translation history")
            }
        }
    }

    companion object {
        private const val FILE_NAME = "translation_history.json"
        const val MAX_ENTRIES = 200
        private const val MAX_TEXT_CHARS = 6000
    }
}
