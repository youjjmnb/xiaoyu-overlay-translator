package com.gameocr.app.translate

import com.gameocr.app.data.OpenAiProvider
import com.gameocr.app.data.Settings
import com.gameocr.app.data.TranslatorEngine
import com.gameocr.app.data.resolveOpenAiProvider
import com.gameocr.app.data.withApiTimeout
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 问屏的一轮问答（问题 + 已完成的答案）。 */
data class ScreenQaTurn(
    val question: String,
    val answer: String,
)

class ScreenQuestionException(
    val httpCode: Int?,
    message: String,
) : RuntimeException(message) {
    /** 与视觉管线同一口径：这些 HTTP 状态多半是端点/模型不接受图片输入。 */
    val mayBeVisionUnsupported: Boolean
        get() = httpCode in setOf(400, 413, 415, 422)
}

/**
 * AI 问屏（小鱼 fast20，挖掘第二轮 N1）的能力门：
 * 视觉问答只走 OpenAI 兼容的视觉请求路径，且必须是用户自备 Key 的自定义服务商。
 * B站翻译是专用翻译模型（Index-Translate），不接受看图问答；其余引擎（含 Anthropic，
 * 其图片消息格式不同，本轮不覆盖）在面板内明确提示切换，不静默失败。
 */
internal object ScreenQuestionCapabilityPolicy {
    /**
     * 返回 null 表示可用；否则返回给用户看的中文原因。
     * 注：OpenAiProvider 只有 CUSTOM / BILIBILI 两值，排除 BILIBILI 即等价于
     * 「必须是用户自备 Key 的自定义服务商」，不存在第三个预置服务商可绕过。
     */
    fun unsupportedReason(settings: Settings): String? = when {
        settings.translatorEngine == TranslatorEngine.ANTHROPIC ->
            "当前是 Anthropic 引擎，问屏暂只支持 OpenAI 兼容引擎，请在设置里切换后再试。"
        settings.translatorEngine != TranslatorEngine.OPENAI ->
            "问屏需要 OpenAI 兼容引擎（且模型支持看图），请在设置里切换翻译引擎后再试。"
        settings.openAiProvider == OpenAiProvider.BILIBILI ->
            "B站翻译是专用翻译模型，不支持看图问答。请在设置里把 OpenAI 服务商切到「自定义」，填入支持视觉的模型与自己的 Key 后再试。"
        settings.apiKey.isBlank() ->
            "当前 OpenAI 兼容配置还没有填写 API Key，填好后才能问屏。"
        else -> null
    }
}

/**
 * 把最近一次截屏图 + 问题发给当前 OpenAI 兼容引擎（流式），支持同一张图多轮追问。
 * 复用与翻译相同的 OkHttp 客户端、超时口径与 chat completions DTO，不新起网络栈；
 * 历史每轮重发（首条 user 消息始终带图），与无状态 chat 接口的惯例一致。
 */
@Singleton
class ScreenQuestionClient @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
) {
    fun askStream(
        settings: Settings,
        imageBase64Jpeg: String,
        history: List<ScreenQaTurn>,
        question: String,
    ): Flow<String> = flow {
        // 执行层复核能力门：UI 层的显示判断只是展示逻辑，任何调用方（包括设置变更
        // 与重组之间的竞态窗口）都不能绕过这里把截屏图发给被拦下的引擎/服务商。
        ScreenQuestionCapabilityPolicy.unsupportedReason(settings)?.let { reason ->
            throw ScreenQuestionException(null, reason)
        }
        val resolved = settings.resolveOpenAiProvider()
        val messages = buildMessages(imageBase64Jpeg, history, question)
        val body = json.encodeToString(
            ChatRequest(
                model = resolved.model,
                messages = messages,
                temperature = 0.3,
                stream = true,
            )
        )
        val request = Request.Builder()
            .url(ensureSlash(resolved.baseUrl) + "chat/completions")
            .header("Authorization", "Bearer ${resolved.apiKey}")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val timedClient = client.withApiTimeout(resolved.apiTimeoutSeconds)
        val response = try {
            timedClient.newCall(request).execute()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            throw ScreenQuestionException(null, "网络请求失败：${error.message ?: "未知错误"}")
        }
        if (!response.isSuccessful) {
            // 服务端原始错误体不进异常消息：网关错误体可能回显请求片段/内部细节，
            // 异常消息会直接展示到 UI。只带状态码，归类提示走 mayBeVisionUnsupported。
            val code = response.code
            response.close()
            throw ScreenQuestionException(code, "HTTP $code")
        }
        val responseBody = response.body ?: run {
            response.close()
            throw ScreenQuestionException(null, "服务返回了空响应")
        }
        val accumulated = StringBuilder()
        var lastEmitAtMs = 0L
        var lastEmitLength = 0
        try {
            responseBody.source().use { source ->
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    when (val event = parseOpenAiStreamLine(line, json)) {
                        is OpenAiStreamEvent.Data -> {
                            if (event.content.isNotEmpty()) {
                                accumulated.append(event.content)
                                // 节流 emit：每 token 全量复制累计串 + 触发 UI 全量重组
                                // 是 O(n²)；50ms 或新增 ≥32 字才发一帧，结束时补发全量。
                                val nowMs = System.currentTimeMillis()
                                if (nowMs - lastEmitAtMs >= 50 ||
                                    accumulated.length - lastEmitLength >= 32
                                ) {
                                    emit(accumulated.toString())
                                    lastEmitAtMs = nowMs
                                    lastEmitLength = accumulated.length
                                }
                            }
                            if (event.finishReason != null) break
                        }
                        OpenAiStreamEvent.Done -> break
                        else -> Unit
                    }
                }
            }
            if (accumulated.length != lastEmitLength) {
                emit(accumulated.toString())
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (error is ScreenQuestionException) throw error
            throw ScreenQuestionException(null, "读取回答失败：${error.message ?: "未知错误"}")
        } finally {
            response.close()
        }
        if (accumulated.isEmpty()) {
            throw ScreenQuestionException(null, "模型没有返回文字回答（可能不支持图片输入）")
        }
    }.flowOn(Dispatchers.IO)

    private fun buildMessages(
        imageBase64Jpeg: String,
        history: List<ScreenQaTurn>,
        question: String,
    ): List<OpenAiRequestMessage> = buildList {
        add(
            OpenAiRequestMessage(
                role = "system",
                content = JsonPrimitive(
                    "你是一个看屏助手。用户会给你一张手机截图并提问。" +
                        "请只依据截图中能看到的内容用简体中文回答，简洁准确；" +
                        "截图里看不清或没有的信息要直说，不要编造。"
                ),
            )
        )
        history.forEachIndexed { index, turn ->
            add(
                OpenAiRequestMessage(
                    role = "user",
                    content = if (index == 0) {
                        userContentWithImage(turn.question, imageBase64Jpeg)
                    } else {
                        JsonPrimitive(turn.question)
                    },
                )
            )
            add(OpenAiRequestMessage(role = "assistant", content = JsonPrimitive(turn.answer)))
        }
        add(
            OpenAiRequestMessage(
                role = "user",
                content = if (history.isEmpty()) {
                    userContentWithImage(question, imageBase64Jpeg)
                } else {
                    JsonPrimitive(question)
                },
            )
        )
    }

    private fun userContentWithImage(text: String, imageBase64Jpeg: String) = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", text)
        })
        add(buildJsonObject {
            put("type", "image_url")
            put("image_url", buildJsonObject {
                put("url", "data:image/jpeg;base64,$imageBase64Jpeg")
                put("detail", "auto")
            })
        })
    }

    private fun ensureSlash(url: String): String = if (url.endsWith("/")) url else "$url/"
}
