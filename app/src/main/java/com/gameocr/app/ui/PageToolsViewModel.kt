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

    init {
        refreshSettings()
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
        val image = lastPageResultStore.latestImageBase64()
        if (image == null) {
            _qaState.value = _qaState.value.copy(error = "截屏图已失效，请重新翻译一页后再问。")
            return
        }
        val history = _qaState.value.turns
        _qaState.value = _qaState.value.copy(asking = true, error = null, streamingAnswer = "")
        viewModelScope.launch {
            try {
                var finalText = ""
                screenQuestionClient.askStream(current, image, history, trimmed).collect { partial ->
                    finalText = partial
                    _qaState.value = _qaState.value.copy(streamingAnswer = partial)
                }
                _qaState.value = _qaState.value.copy(
                    turns = history + ScreenQaTurn(trimmed, finalText.trim()),
                    streamingAnswer = null,
                    asking = false,
                )
            } catch (error: Throwable) {
                val message = when {
                    error is ScreenQuestionException && error.mayBeVisionUnsupported ->
                        "当前模型可能不支持图片输入（${error.message}）。请换一个支持视觉的模型后再试。"
                    error is ScreenQuestionException -> "问屏失败：${error.message}"
                    else -> "问屏失败：${error.message ?: "未知错误"}"
                }
                _qaState.value = _qaState.value.copy(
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
            _imageMessage.value = if (uri != null) {
                "译图已保存到相册（Pictures/屏译小鱼版）。"
            } else {
                "保存失败，请稍后再试。"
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
    }
}
