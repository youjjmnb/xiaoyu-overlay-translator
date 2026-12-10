package com.gameocr.app.ocr

import android.graphics.Bitmap
import com.gameocr.app.data.AutoOcrRoute
import com.gameocr.app.data.AutoOcrRoutingPolicy
import com.gameocr.app.data.OcrEngineKind
import com.gameocr.app.data.PreprocessOptions
import com.gameocr.app.data.Settings
import com.gameocr.app.data.needsRawBitmap
import com.gameocr.app.download.ModelReadinessChecker
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import com.gameocr.app.util.VerticalDiagnosticLog

internal data class AutomaticOcrResult(val blocks: List<TextBlock>, val manga: Boolean = false)

/**
 * Auto picks its engine only after OCR has started, so callers pass the original image (see
 * [com.gameocr.app.data.needsRawBitmap]) and the user's invert/binarize are applied here per
 * candidate. Engines that need original detail (Japanese, Manga OCR) keep the untouched image.
 */
internal object AutoOcrPreprocessPolicy {
    /** Only tonal steps; upscaling already happened in the caller and changes box coordinates. */
    fun tonalOptions(preprocess: PreprocessOptions): PreprocessOptions? =
        PreprocessOptions(invert = preprocess.invert, binarize = preprocess.binarize).takeIf { it.anyEnabled() }

    fun usesTonal(kind: OcrEngineKind): Boolean = !kind.needsRawBitmap
}

@Singleton
class AutomaticOcrRecognizer @Inject constructor(
    private val mlKit: MlKitOcrEngine,
    private val identifier: OcrTextLanguageIdentifier,
    private val readiness: ModelReadinessChecker,
    private val optionalModule: MlKitOcrModuleManager,
) {
    internal suspend fun recognize(
        bitmap: Bitmap,
        settings: Settings,
        recognize: suspend (Bitmap, OcrEngineKind, Settings) -> List<TextBlock>,
    ): AutomaticOcrResult {
        // Per-invocation caches only: concurrent gallery/screen jobs and page turns cannot share a language guess.
        val ready = mutableMapOf<AutoOcrRoute, Boolean>()
        val devanagariReady = optionalModule.available()
        suspend fun route(language: String): AutoOcrRoute? = withContext(Dispatchers.IO) {
            AutoOcrRoutingPolicy.resolve(settings, language) { choice ->
                ready.getOrPut(choice) {
                    when (choice.engine) {
                        OcrEngineKind.PADDLE_ONNX -> readiness.paddle(choice.paddleVersion).ready
                        OcrEngineKind.MANGA_OCR_JA -> readiness.mangaOcr().ready
                        OcrEngineKind.ML_KIT_DEVANAGARI -> devanagariReady
                        else -> true
                    }
                }
            }
        }
        // Translation source language must not bypass automatic OCR language detection.
        val languageCache = mutableMapOf<String, String?>()
        suspend fun tag(blocks: List<TextBlock>): List<TextBlock> = blocks.map { block ->
            // Cache is bounded to this frame, with bounded samples. Never retain screenshot text globally.
            val sample = block.text.take(1000)
            val language = when {
                languageCache.containsKey(sample) -> languageCache[sample]
                languageCache.size >= 128 -> null
                else -> identifier.identify(sample).also { languageCache[sample] = it }
            }
            block.copy(recognizedLanguage = language)
        }
        fun evidence(blocks: List<TextBlock>) = blocks.map {
            AutoOcrEvidence(it.text, it.recognizedLanguage, it.confidence)
        }

        val tonal = AutoOcrPreprocessPolicy.tonalOptions(settings.preprocess)
        var toned: Bitmap? = null
        fun inputFor(kind: OcrEngineKind): Bitmap =
            if (tonal == null || !AutoOcrPreprocessPolicy.usesTonal(kind)) bitmap
            else toned ?: BitmapPreprocessor.apply(bitmap, tonal).also { toned = it }
        try {
            // Compare every script candidate: language ID cannot validate glyphs that OCR misread.
            val passes = linkedMapOf<OcrEngineKind, List<TextBlock>>()
            // 本地构建补丁（小鱼）：源语言已固定时只跑对应文字的识别通道，不再把
            // 日/韩/中/拉丁四套全跑一遍再仲裁——密集英文页能省掉大半识别时间。
            // 源语言为自动检测或其它文字时保持原有全通道行为；精修阶段仍可按需
            // 补跑其它引擎（下方 passes[selected.engine] 缺失时现场识别）。
            // 语言匹配统一取主标签（en-US / ja-JP 与 zh-CN 同等对待），
            // 旧写法只有 zh 用 startsWith，带地区后缀的 en/ja/ko 会掉进全通道。
            val allKinds = listOf(OcrEngineKind.ML_KIT_JAPANESE, OcrEngineKind.ML_KIT_KOREAN,
                OcrEngineKind.ML_KIT_CHINESE, OcrEngineKind.ML_KIT_LATIN)
            val passKinds = when (settings.sourceLang.substringBefore('-').lowercase()) {
                "en" -> listOf(OcrEngineKind.ML_KIT_LATIN)
                "zh" -> listOf(OcrEngineKind.ML_KIT_CHINESE, OcrEngineKind.ML_KIT_LATIN)
                "ja" -> listOf(OcrEngineKind.ML_KIT_JAPANESE, OcrEngineKind.ML_KIT_LATIN)
                "ko" -> listOf(OcrEngineKind.ML_KIT_KOREAN, OcrEngineKind.ML_KIT_LATIN)
                else -> allKinds
            }
            suspend fun runPass(kind: OcrEngineKind) {
                val blocks = try {
                    tag(mlKit.recognize(inputFor(kind), kind, settings))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (kind != OcrEngineKind.ML_KIT_DEVANAGARI) throw error
                    Timber.w(error, "Optional OCR module failed; keep bundled OCR results")
                    return
                }
                passes[kind] = blocks
                Timber.tag("AutoOCR").d("candidate=%s blocks=%d score=%.3f languages=%s", kind,
                    blocks.size, AutoOcrLanguagePolicy.score(evidence(blocks)),
                    blocks.map { it.recognizedLanguage }.distinct())
            }
            // 天城文通道只在全通道（自动/其它源语言）时无条件跑；源语言已固定时
            // 不白跑一整套，混排兜底触发时再补（见下方 fallback）。
            for (kind in passKinds +
                if (devanagariReady && passKinds.size == allKinds.size) {
                    listOf(OcrEngineKind.ML_KIT_DEVANAGARI)
                } else {
                    emptyList()
                }) {
                runPass(kind)
            }
            var best = selectAutoOcrRegions(passes.values.flatten(),
                { AutoOcrEvidence(it.text, it.recognizedLanguage, it.confidence) }, ::overlaps)
            // 砍通道兜底：源语言固定只跑了部分通道时，若结果为空、或结果里出现大量
            // 未跑通道才覆盖的文字（混排页/源语言设错），补跑其余通道重新仲裁，
            // 避免整段文字被静默丢掉。纯目标语言页不触发，速度收益保留。
            if (passKinds.size < allKinds.size &&
                (best.isEmpty() || foreignScriptRatio(best, passKinds) > 0.3)
            ) {
                Timber.tag("AutoOCR").i(
                    "narrowed passes look wrong (blocks=%d foreignRatio=%.2f); run remaining channels",
                    best.size, foreignScriptRatio(best, passKinds),
                )
                for (kind in allKinds.filter { it !in passes }) runPass(kind)
                if (devanagariReady && OcrEngineKind.ML_KIT_DEVANAGARI !in passes) {
                    runPass(OcrEngineKind.ML_KIT_DEVANAGARI)
                }
                best = selectAutoOcrRegions(passes.values.flatten(),
                    { AutoOcrEvidence(it.text, it.recognizedLanguage, it.confidence) }, ::overlaps)
            }
            best.filter { winner -> passes.values.flatten().any { candidate ->
                overlaps(winner, candidate) && candidate.text.any { it in '\uac00'..'\ud7af' }
            } }.take(24).forEach { winner ->
                passes.forEach { (kind, candidates) ->
                    candidates.filter { overlaps(winner, it) }.take(8).forEach { candidate ->
                        VerticalDiagnosticLog.i("auto OCR candidate engine=$kind box=${candidate.boundingBox} " +
                            "confidence=${candidate.confidence} language=${candidate.recognizedLanguage} " +
                            "score=${AutoOcrLanguagePolicy.score(evidence(listOf(candidate)))} " +
                            "selected=${candidate === winner} text=${VerticalDiagnosticLog.text(candidate.text.take(80))}")
                    }
                }
            }
            if (best.isEmpty()) return AutomaticOcrResult(best)

            val groups = best.filter { it.recognizedLanguage != null }.groupBy { it.recognizedLanguage!! }
            var result = best
            var usedManga = false
            // One refinement per detected language, never recursive Auto calls or an unbounded retry queue.
            for ((language) in groups.entries.sortedByDescending { it.value.sumOf { b -> b.text.length } }.take(4)) {
                val selected = route(language) ?: continue
                val effective = AutoOcrRoutingPolicy.settingsFor(settings, language, selected)
                val refined = try {
                    passes[selected.engine] ?: tag(recognize(inputFor(selected.engine), selected.engine, effective))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Timber.tag("AutoOCR").w(error, "Refinement failed language=%s engine=%s; keep bootstrap", language, selected.engine)
                    continue
                }
                val usable = selectAutoOcrRegions(refined.filter { candidate ->
                    AutoOcrLanguagePolicy.canRefine(
                        evidence(result.filter { overlaps(candidate, it) }),
                        AutoOcrEvidence(candidate.text, candidate.recognizedLanguage, candidate.confidence),
                        language,
                    )
                }, { AutoOcrEvidence(it.text, it.recognizedLanguage, it.confidence) }, ::overlaps)
                val replaced = replaceAutoOcrRegions(result, usable, language, { it.recognizedLanguage }, ::overlaps)
                if (replaced != result) {
                    result = replaced
                    usedManga = usedManga || selected.engine == OcrEngineKind.MANGA_OCR_JA
                }
            }
            Timber.tag("AutoOCR").i("bootstrap=regions passes=%d languages=%s blocks=%d", passes.size, groups.keys, result.size)
            // Parent IDs are local to each OCR pass and cannot identify a shared parent after mixing passes.
            return AutomaticOcrResult(result.map { it.copy(parentRegionId = null) }
                .sortedWith(compareBy({ it.boundingBox.top }, { it.boundingBox.left })), usedManga)
        } finally {
            // OCR passes are complete here; the toned copy is owned by this call.
            toned?.takeIf { it !== bitmap }?.recycle()
        }
    }

    /**
     * 结果文本里「已跑通道不覆盖的文字」占比：汉字/假名/谚文/天城文码点中，
     * 不属于任何已跑通道覆盖范围的那部分 / 全部非空白字符。占比高说明页面是
     * 混排或源语言设错，砍掉的通道需要补跑。
     */
    private fun foreignScriptRatio(blocks: List<TextBlock>, ranKinds: List<OcrEngineKind>): Double {
        fun covered(c: Char): Boolean = when {
            c in '\u4e00'..'\u9fff' ->
                OcrEngineKind.ML_KIT_CHINESE in ranKinds || OcrEngineKind.ML_KIT_JAPANESE in ranKinds
            c in '\u3040'..'\u30ff' -> OcrEngineKind.ML_KIT_JAPANESE in ranKinds
            c in '\uac00'..'\ud7af' -> OcrEngineKind.ML_KIT_KOREAN in ranKinds
            c in '\u0900'..'\u097f' -> OcrEngineKind.ML_KIT_DEVANAGARI in ranKinds
            else -> true
        }
        var total = 0
        var foreign = 0
        for (block in blocks) {
            for (c in block.text) {
                if (c.isWhitespace()) continue
                total++
                if (!covered(c)) foreign++
            }
        }
        return if (total == 0) 0.0 else foreign.toDouble() / total
    }

    private fun overlaps(a: TextBlock, b: TextBlock): Boolean {
        val x = (minOf(a.boundingBox.right, b.boundingBox.right) - maxOf(a.boundingBox.left, b.boundingBox.left)).coerceAtLeast(0)
        val y = (minOf(a.boundingBox.bottom, b.boundingBox.bottom) - maxOf(a.boundingBox.top, b.boundingBox.top)).coerceAtLeast(0)
        val area = minOf(a.boundingBox.width().toLong() * a.boundingBox.height(), b.boundingBox.width().toLong() * b.boundingBox.height())
        return area > 0 && x.toLong() * y >= area * 0.5
    }
}
