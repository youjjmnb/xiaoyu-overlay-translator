package com.gameocr.app.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.gameocr.app.data.LastPageResultStore
import com.gameocr.app.data.Settings
import com.gameocr.app.data.SettingsRepository
import com.gameocr.app.data.NodeDirectMode
import com.gameocr.app.data.TranslatorEngine
import com.gameocr.app.data.resolveOpenAiProvider
import com.gameocr.app.data.usesBilibiliTranslation
import com.gameocr.app.overlay.TranslatedPageImageComposer
import com.gameocr.app.translate.ScreenQaTurn
import com.gameocr.app.translate.ScreenQuestionClient
import com.gameocr.app.translate.ScreenQuestionCapabilityPolicy
import com.gameocr.app.translate.ScreenQuestionException
import com.gameocr.app.util.LastPageTiming
import com.gameocr.app.util.RuntimePerformanceDiagnostics
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「本页工具」面板（小鱼 fast20）：AI 问屏（N1）/ 保存分享译后图（N2）/ 引擎延迟可见（N4）。
 * 全部状态在本 ViewModel，不进 SettingsScreen（守 $55 捕获红线）。
 */
@HiltViewModel
class PageToolsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val lastPageResultStore: LastPageResultStore,
    private val performanceDiagnostics: RuntimePerformanceDiagnostics,
    private val screenQuestionClient: ScreenQuestionClient,
) : ViewModel() {

    val pageResult: StateFlow<LastPageResultStore.PageResult?> = lastPageResultStore.result
    val pageTiming: StateFlow<LastPageTiming?> = performanceDiagnostics.lastPageTiming

    private val _settings = MutableStateFlow<Settings?>(null)
    val settings: StateFlow<Settings?> = _settings.asStateFlow()

    data class QaState(
        val turns: List<ScreenQaTurn> = emptyList(),
        val streamingAnswer: String? = null,
        val asking: Boolean = false,
        val error: String? = null,
    )

    private val _qaState = MutableStateFlow(QaState())
    val qaState: StateFlow<QaState> = _qaState.asStateFlow()

    private val _imageMessage = MutableStateFlow<String?>(null)
    val imageMessage: StateFlow<String?> = _imageMessage.asStateFlow()

    /** 问答历史绑定的页 session；换页后旧问答必须作废，不能配新图一起发出去。 */
    private var qaSessionId: Long? = null

    /** 问屏首次外发的知情同意（持久化，同意一次后不再弹）。 */
    private val qaConsentPrefs =
        appContext.getSharedPreferences("page_tools", Context.MODE_PRIVATE)
    private val _qaConsentGiven = MutableStateFlow(
        qaConsentPrefs.getBoolean(KEY_QA_CONSENT, false)
    )
    val qaConsentGiven: StateFlow<Boolean> = _qaConsentGiven.asStateFlow()

    init {
        refreshSettings()
        viewModelScope.launch {
            lastPageResultStore.result.collect { result ->
                if (result != null && qaSessionId != null && result.sessionId != qaSessionId) {
                    // 已换页：旧问答与旧图绑定，清掉，别让用户对着新图看到旧问答。
                    qaSessionId = result.sessionId
                    _qaState.value = QaState()
                }
            }
        }
    }

    fun grantQaConsent() {
        qaConsentPrefs.edit().putBoolean(KEY_QA_CONSENT, true).apply()
        _qaConsentGiven.value = true
    }

    /** 问屏本次会把截屏图发到哪里（给首次确认弹窗与提示行用具体去向，不含 Key）。 */
    fun qaDestinationLabel(): String {
        val current = _settings.value ?: return "当前引擎"
        val resolved = current.resolveOpenAiProvider()
        val host = runCatching {
            java.net.URI(resolved.baseUrl).host
        }.getOrNull() ?: resolved.baseUrl
        return "服务商 ${resolved.openAiProvider.name} · 模型 ${resolved.model} · 地址 $host"
    }

    fun refreshSettings() {
        viewModelScope.launch {
            _settings.value = runCatching { settingsRepository.get() }.getOrNull()
        }
    }

    /** 问屏能力门：用当前设置判定（不是翻译当时的快照，用户可能已换引擎）。 */
    fun qaUnsupportedReason(): String? {
        val current = _settings.value ?: return "设置尚未加载完成，请稍候。"
        if (!lastPageResultStore.hasPage()) return "还没有截屏图：先用悬浮球翻译一页，再回来问屏。"
        return ScreenQuestionCapabilityPolicy.unsupportedReason(current)
    }

    fun ask(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return
        val current = _settings.value ?: return
        if (_qaState.value.asking) return
        // 执行层复核能力门（不依赖 UI 是否把输入框画出来）。
        ScreenQuestionCapabilityPolicy.unsupportedReason(current)?.let { reason ->
            _qaState.value = _qaState.value.copy(error = reason)
            return
        }
        val image = lastPageResultStore.latestImageBase64()
        if (image == null) {
            _qaState.value = _qaState.value.copy(error = "截屏图已失效，请重新翻译一页后再问。")
            return
        }
        // 问答历史与截屏图按页绑定：换过页就作废旧问答，绝不把上一页的问答配新图发出去；
        // 历史同时截断到最近几轮，避免每轮全量重发越滚越大。
        val sessionId = lastPageResultStore.currentSessionId()
        val history = if (sessionId != null && sessionId == qaSessionId) {
            _qaState.value.turns.takeLast(MAX_QA_HISTORY_TURNS)
        } else {
            qaSessionId = sessionId
            emptyList()
        }
        _qaState.value = _qaState.value.copy(
            turns = history,
            asking = true,
            error = null,
            streamingAnswer = "",
        )
        viewModelScope.launch {
            var finalText = ""
            try {
                screenQuestionClient.askStream(current, image, history, trimmed).collect { partial ->
                    finalText = partial
                    _qaState.value = _qaState.value.copy(streamingAnswer = partial)
                }
                _qaState.value = _qaState.value.copy(
                    turns = (history + ScreenQaTurn(trimmed, finalText.trim()))
                        .takeLast(MAX_QA_HISTORY_TURNS),
                    streamingAnswer = null,
                    asking = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val message = when {
                    error is ScreenQuestionException && error.mayBeVisionUnsupported ->
                        "当前模型可能不支持图片输入（${error.message}）。请换一个支持视觉的模型后再试。"
                    error is ScreenQuestionException -> "问屏失败：${error.message}"
                    else -> "问屏失败：${error.message ?: "未知错误"}"
                }
                // 断流时已流出的半截回答保留为一轮（标注未完成），不整段丢弃。
                val partialTurn = if (finalText.isNotBlank()) {
                    listOf(
                        ScreenQaTurn(
                            trimmed,
                            finalText.trim() + "\n（连接中断，回答未完成）",
                        )
                    )
                } else {
                    emptyList()
                }
                _qaState.value = _qaState.value.copy(
                    turns = (history + partialTurn).takeLast(MAX_QA_HISTORY_TURNS),
                    streamingAnswer = null,
                    asking = false,
                    error = message,
                )
            }
        }
    }

    /** 流光效果开关（小鱼 fast22）：写回全局设置并刷新本页快照。 */
    fun setAuroraShimmerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                settingsRepository.update { it.copy(auroraShimmerEnabled = enabled) }
            }
            refreshSettings()
        }
    }

    /** 节点直取三态切换（小鱼 fast21）：写回全局设置并刷新本页快照。 */
    fun setNodeDirectMode(mode: NodeDirectMode) {
        viewModelScope.launch {
            runCatching {
                settingsRepository.update { it.copy(nodeDirectMode = mode) }
            }
            refreshSettings()
        }
    }

    /** 慢时建议的一键切换：把翻译引擎切到 Google（求快口径与实测结论一致）。 */
    fun switchEngineToGoogle() {
        viewModelScope.launch {
            runCatching {
                settingsRepository.update { it.copy(translatorEngine = TranslatorEngine.GOOGLE) }
            }
            refreshSettings()
        }
    }

    fun currentEngineDisplayName(): String {
        val current = _settings.value ?: return "—"
        return if (current.usesBilibiliTranslation()) "B站翻译" else current.translatorEngine.name
    }

    /** 合成译后图（原图副本 + 译文块），无可用结果时返回 null。 */
    suspend fun composeTranslatedImage(): Bitmap? = withContext(Dispatchers.Default) {
        val page = pageResult.value ?: return@withContext null
        if (page.blocks.none { it.translatedText.isNotBlank() }) return@withContext null
        val snapshot = page.settings
        val density = appContext.resources.displayMetrics.scaledDensity
        TranslatedPageImageComposer.compose(
            source = page.bitmap,
            blocks = page.blocks,
            bgColor = snapshot.customBgColor,
            fgColor = snapshot.customFgColor,
            baseTextSizePx = snapshot.overlayTextSizeSp * density,
        )
    }

    fun saveTranslatedImage() {
        viewModelScope.launch {
            val bitmap = composeTranslatedImage()
            if (bitmap == null) {
                _imageMessage.value = "还没有可保存的译图，先用悬浮球翻译一页。"
                return@launch
            }
            val uri = runCatching { saveBitmapToPictures(appContext, bitmap) }.getOrNull()
            _imageMessage.value = when {
                uri == null -> "保存失败，请稍后再试。"
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    "译图已保存到相册（Pictures/屏译小鱼版）。"
                // Android 9 及以下无存储权限时只能写应用专属目录，相册里看不到，如实告知。
                else -> "译图已保存到应用专属目录（Android/data 下的 Pictures/屏译小鱼版），" +
                    "相册里看不到；想发出去可用「分享译图」。"
            }
            if (bitmap !== pageResult.value?.bitmap) bitmap.recycle()
        }
    }

    /** 准备分享用的译图文件 Uri；失败返回 null。分享 Intent 由界面层拉起。 */
    suspend fun prepareShareImage(): Uri? {
        val bitmap = composeTranslatedImage() ?: return null
        val uri = runCatching { writeShareCache(appContext, bitmap) }.getOrNull()
        if (bitmap !== pageResult.value?.bitmap) bitmap.recycle()
        return uri
    }

    fun consumeImageMessage() {
        _imageMessage.value = null
    }

    private suspend fun saveBitmapToPictures(context: Context, bitmap: Bitmap): Uri? =
        withContext(Dispatchers.IO) {
            val name = "translated_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/屏译小鱼版",
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values,
                ) ?: return@withContext null
                try {
                    val written = context.contentResolver.openOutputStream(uri)?.use { output ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                    } ?: false
                    if (!written) {
                        context.contentResolver.delete(uri, null, null)
                        return@withContext null
                    }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    context.contentResolver.update(uri, values, null, null)
                    uri
                } catch (error: Exception) {
                    // 写入/更新抛异常时删掉 IS_PENDING 的占位行，不留相册里的孤儿条目。
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    throw error
                }
            } else {
                val dir = File(
                    context.getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                    "屏译小鱼版",
                ).apply { mkdirs() }
                val file = File(dir, name)
                FileOutputStream(file).use { output ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                }
                Uri.fromFile(file)
            }
        }

    private suspend fun writeShareCache(context: Context, bitmap: Bitmap): Uri =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "page_tools").apply { mkdirs() }
            val file = File(dir, "translated_page.png")
            FileOutputStream(file).use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.logfileprovider",
                file,
            )
        }

    companion object {
        /** 翻译总耗时超过此阈值（毫秒）时给出切换引擎建议。 */
        const val SLOW_TOTAL_THRESHOLD_MS: Long = 8_000L

        /** 问屏历史保留的最近轮数（每轮都随请求重发，须有上限）。 */
        private const val MAX_QA_HISTORY_TURNS: Int = 6

        private const val KEY_QA_CONSENT: String = "qa_first_send_consent"
    }
}
