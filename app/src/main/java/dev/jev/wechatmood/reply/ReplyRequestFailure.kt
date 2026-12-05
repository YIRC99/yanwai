package dev.jev.wechatmood.reply

import org.json.JSONObject

internal enum class ReplyFailureKind(val guidance: String) {
    NETWORK("连接超时或网络中断，请检查网络后重试"),
    AUTH("API Key 或模型权限不可用，请检查模型配置"),
    QUOTA("模型账户额度不足，请检查余额或配额"),
    RATE_LIMIT("请求过于频繁，请稍后重试"),
    CONTEXT_LIMIT("输入超过模型长度上限，请减少参考消息或换用更大上下文的模型"),
    IMAGE_UNSUPPORTED("当前模型不支持图片输入"),
    IMAGE_UNAVAILABLE("待整理图片暂时无法使用，已保留本批消息"),
    BAD_REQUEST("模型服务拒绝了请求，请检查模型与接口配置"),
    ENDPOINT("接口地址或模型名不可用，请检查模型配置"),
    REDIRECT("模型接口发生重定向，请填写最终地址"),
    SERVICE("模型服务暂不可用，请稍后重试"),
    TRUNCATED("模型输出被截断，请换用输出上限更高的模型后重试"),
    MODEL_OUTPUT("模型返回格式不完整或无法解析，请重试或更换模型"),
    UNKNOWN("整理遇到未知错误，请重试")
}

/** Only these local messages and numeric status codes may reach the UI or diagnostic journal. */
internal class ReplyRequestFailure(val kind: ReplyFailureKind, val httpStatus: Int? = null,
    val rejectsStreamOptions: Boolean = false) :
    IllegalStateException(kind.guidance + (httpStatus?.let { "（HTTP $it）" } ?: "")) {
    val diagnostic get() = "reason=${kind.name}" + (httpStatus?.let { " http=$it" } ?: "")

    companion object {
        private val authCodes = setOf("invalid_api_key", "authentication_error", "permission_denied")
        private val quotaCodes = setOf("insufficient_quota", "insufficient_balance", "quota_exceeded", "billing_hard_limit_reached")
        private val imageCodes = setOf("image_input_not_supported", "unsupported_image_input")
        private val invalidRequestStatuses = setOf(400, 415, 422)

        fun service(status: Int?, error: JSONObject?): ReplyRequestFailure {
            val codes = listOfNotNull(error?.optString("code"), error?.optString("type")).map { it.lowercase() }
            val message = error?.optString("message").orEmpty().lowercase()
            val rejectsImage = codes.any(imageCodes::contains) || ("unsupported_modality" in codes && "image" in message) ||
                imageCapability.containsMatchIn(message)
            val kind = when {
                status == 401 || status == 403 || codes.any(authCodes::contains) -> ReplyFailureKind.AUTH
                status == 402 || codes.any(quotaCodes::contains) -> ReplyFailureKind.QUOTA
                status == 429 || "rate_limit_exceeded" in codes -> ReplyFailureKind.RATE_LIMIT
                status == 404 -> ReplyFailureKind.ENDPOINT
                status != null && status in 300..399 -> ReplyFailureKind.REDIRECT
                status != null && status >= 500 -> ReplyFailureKind.SERVICE
                status == 413 || "context_length_exceeded" in codes || message.contains("maximum context length") ||
                    message.contains("context length exceeded") -> ReplyFailureKind.CONTEXT_LIMIT
                rejectsImage && (status == null || status in invalidRequestStatuses) -> ReplyFailureKind.IMAGE_UNSUPPORTED
                status in invalidRequestStatuses -> ReplyFailureKind.BAD_REQUEST
                else -> ReplyFailureKind.SERVICE
            }
            val rejectsOptions = status in setOf(400, 422) && listOf("stream_options", "include_usage").any {
                message.contains(it) || error?.optString("param").orEmpty().contains(it)
            }
            return ReplyRequestFailure(kind, status, rejectsOptions)
        }

        private val imageCapability = Regex(
            """(?:does not support|doesn't support|cannot accept) (?:images|image (?:input|content)|vision|multimodal input)\b""" +
            """|(?:images|image input|image_url|vision) (?:is |are )?(?:not supported|unsupported|only supported by certain models)""" +
            """|only supports? text (?:input|content)|不支持(?:图片|图像|视觉|多模态)(?:输入)?(?!格式|类型|大小)""")
    }
}
