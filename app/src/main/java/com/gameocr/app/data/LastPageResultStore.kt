package com.gameocr.app.data

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import com.gameocr.app.ocr.TextBlock
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一块已译文本在截屏图坐标系中的位置与译文（供「本页工具」合成译图 / 问屏使用）。 */
data class LastPageBlock(
    val blockIndex: Int,
    val box: Rect,
    val sourceText: String,
    val translatedText: String,
)

/**
 * 最近一页悬浮球翻译的完整结果（截屏图 + 文本块 + 译文 + 当时设置快照）。
 *
 * 小鱼 fast20 新增：AI 问屏（N1）需要最近一次截屏图，保存/分享译后图（N2）需要
 * 原图 + 块坐标 + 译文。CaptureService 原流程在 OCR 后即回收截屏位图，这里在回收前
 * 留一份降采样副本（长边 ≤ [MAX_LONG_EDGE]，与视觉上下文管线同一口径），仅内存保存、
 * 不落盘，新的一页翻译会整份替换并回收旧图。进程重启即清空，符合上游的隐私取向。
 */
@Singleton
class LastPageResultStore @Inject constructor() {

    data class PageResult(
        val sessionId: Long,
        val capturedAtMs: Long,
        /** 降采样后的截屏图（块坐标已按同一比例换算到此图坐标系）。 */
        val bitmap: Bitmap,
        val blocks: List<LastPageBlock>,
        val settings: Settings,
    )

    private val lock = Any()
    private val _result = MutableStateFlow<PageResult?>(null)
    val result: StateFlow<PageResult?> = _result.asStateFlow()

    private var pendingSessionId: Long = 0L
    private var pendingBitmap: Bitmap? = null
    private var pendingBlocks: List<TextBlock> = emptyList()
    private var pendingSettings: Settings? = null
    private var pendingCapturedAtMs: Long = 0L
    private var pendingImageBase64: String? = null
    /** 已发布结果的图 base64 缓存：发布时（后台线程）编码一次，问屏直接取，避免每次提问在调用线程重编码。 */
    private var publishedImageBase64: String? = null

    /**
     * 在截屏位图被回收前由 CaptureService 调用：留一份降采样副本 + 块列表 + 设置快照。
     * 译文随后经 [updateTranslations] 补齐（翻译是异步完成的）。
     */
    fun stashPage(
        sessionId: Long,
        source: Bitmap,
        blocks: List<TextBlock>,
        settings: Settings,
    ) {
        val copy = downscaleCopy(source)
        val scaleX = if (source.width > 0) copy.width.toFloat() / source.width else 1f
        val scaleY = if (source.height > 0) copy.height.toFloat() / source.height else 1f
        val scaledBlocks = blocks.map { block ->
            TextBlock(
                text = block.text,
                boundingBox = Rect(
                    (block.boundingBox.left * scaleX).roundToInt(),
                    (block.boundingBox.top * scaleY).roundToInt(),
                    (block.boundingBox.right * scaleX).roundToInt(),
                    (block.boundingBox.bottom * scaleY).roundToInt(),
                ),
                confidence = block.confidence,
                recognizedLanguage = block.recognizedLanguage,
                layoutOrientation = block.layoutOrientation,
            )
        }
        val base64 = encodeJpegBase64(copy)
        synchronized(lock) {
            // 上一份未发布（无 UI 引用）的待补齐图可以直接回收；已发布的结果图可能正被
            // 「本页工具」界面显示，只断引用交给 GC，避免 use-recycled-bitmap 崩溃。
            pendingBitmap?.let { if (!it.isRecycled) it.recycle() }
            _result.value = null
            publishedImageBase64 = null
            pendingSessionId = sessionId
            pendingBitmap = copy
            pendingBlocks = scaledBlocks
            pendingSettings = settings
            pendingCapturedAtMs = System.currentTimeMillis()
            pendingImageBase64 = base64
        }
    }

    /** 整页翻译完成时补齐译文（blockIndex → 译文）；session 不匹配则忽略（已被新一页取代）。 */
    fun updateTranslations(sessionId: Long, translationsByBlock: Map<Int, String>) {
        val publishedBitmap = synchronized(lock) {
            if (sessionId != pendingSessionId) return
            val bitmap = pendingBitmap ?: return
            val settings = pendingSettings ?: return
            if (translationsByBlock.isEmpty()) return
            val merged = pendingBlocks.mapIndexed { index, block ->
                LastPageBlock(
                    blockIndex = index,
                    box = Rect(block.boundingBox),
                    sourceText = block.text,
                    translatedText = translationsByBlock[index].orEmpty(),
                )
            }
            _result.value = PageResult(
                sessionId = sessionId,
                capturedAtMs = pendingCapturedAtMs,
                bitmap = bitmap,
                blocks = merged,
                settings = settings,
            )
            // 位图所有权已转移给已发布结果，待补齐字段清空但不回收图。
            pendingBitmap = null
            pendingBlocks = emptyList()
            pendingSettings = null
            pendingImageBase64 = null
            bitmap
        }
        // 发布时顺手把 base64 编码好（锁外编码、本方法在翻译完成路径上非 UI 线程调用），
        // 问屏取图就不用每次在点击回调里同步压缩 + 编码整页图。回填时按 session 校验，
        // 期间已被新一页取代就不写缓存。
        val encoded = encodeJpegBase64(publishedBitmap)
        if (encoded != null) {
            synchronized(lock) {
                if (_result.value?.sessionId == sessionId) {
                    publishedImageBase64 = encoded
                }
            }
        }
    }

    /** 最近一页截屏图的 JPEG base64（问屏请求用）；尚无整页结果时返回待补齐阶段的图。 */
    fun latestImageBase64(): String? = synchronized(lock) {
        pendingImageBase64 ?: publishedImageBase64
            ?: _result.value?.let { encodeJpegBase64(it.bitmap) }
    }

    /** 当前留存页（待补齐或已发布）的 sessionId；没有任何留存时为 null。问屏用它把问答历史绑定到页。 */
    fun currentSessionId(): Long? = synchronized(lock) {
        _result.value?.sessionId ?: if (pendingBitmap != null) pendingSessionId else null
    }

    fun hasPage(): Boolean = synchronized(lock) {
        _result.value != null || pendingBitmap != null
    }

    /**
     * 整份清空（已发布结果 + 待补齐页）。节点直取接管新一页时调用：直取页没有截屏图，
     * 不能让上一张 OCR 页的结果继续冒充「最近一页」被本页工具/问屏使用。
     * 待补齐图未被 UI 引用，可直接回收；已发布图只断引用交 GC（同 stashPage 的口径）。
     */
    fun clear() {
        synchronized(lock) {
            pendingBitmap?.let { if (!it.isRecycled) it.recycle() }
            pendingBitmap = null
            pendingBlocks = emptyList()
            pendingSettings = null
            pendingImageBase64 = null
            publishedImageBase64 = null
            pendingSessionId = 0L
            _result.value = null
        }
    }

    /** 某页在译文补齐前失败/过期时丢弃它的待补齐图，避免 hasPage() 永久误报 true。 */
    fun discardPending(sessionId: Long) {
        synchronized(lock) {
            if (sessionId != pendingSessionId) return
            pendingBitmap?.let { if (!it.isRecycled) it.recycle() }
            pendingBitmap = null
            pendingBlocks = emptyList()
            pendingSettings = null
            pendingImageBase64 = null
        }
    }

    private fun downscaleCopy(source: Bitmap): Bitmap {
        val longEdge = maxOf(source.width, source.height)
        val scale = (MAX_LONG_EDGE.toFloat() / longEdge).coerceAtMost(1f)
        val targetWidth = (source.width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (source.height * scale).roundToInt().coerceAtLeast(1)
        return if (targetWidth == source.width && targetHeight == source.height) {
            source.copy(source.config ?: Bitmap.Config.ARGB_8888, false)
        } else {
            Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
        }
    }

    private fun encodeJpegBase64(bitmap: Bitmap): String? = runCatching {
        val bytes = ByteArrayOutputStream().use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) return null
            output.toByteArray()
        }
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    }.getOrNull()

    private companion object {
        const val MAX_LONG_EDGE = 1536
        const val JPEG_QUALITY = 88
    }
}
