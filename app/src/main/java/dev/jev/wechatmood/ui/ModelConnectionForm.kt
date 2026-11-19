package dev.jev.wechatmood.ui

import android.view.View
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.databinding.ModelConnectionFieldsBinding
import dev.jev.wechatmood.reply.ReplySettings

internal fun ModelConnectionFieldsBinding.rawInput() = ModelConnectionDraftState.Input(
    endpoint.text.toString(), apiKey.text.toString(), model.text.toString()
)

internal fun ModelConnectionFieldsBinding.readConnection(
    requireModel: Boolean,
    reportError: (String) -> Unit,
): ReplySettings? {
    endpointLayout.error = null
    keyLayout.error = null
    modelLayout.error = null
    val missing = when {
        endpoint.text.isNullOrBlank() -> endpointLayout to "请填写 API 地址"
        apiKey.text.isNullOrBlank() -> keyLayout to "请填写 API Key"
        requireModel && model.text.isNullOrBlank() -> modelLayout to "请选择或填写模型 ID"
        else -> null
    }
    if (missing != null) {
        missing.first.error = missing.second
        missing.first.editText?.requestFocus()
        return null
    }
    return try {
        ReplySettings.fromInput(endpoint.text.toString(), apiKey.text.toString(),
            if (requireModel) model.text.toString() else "").also { MoodLog.protect(it.apiKey) }
    } catch (error: IllegalArgumentException) {
        reportError(error.message.orEmpty())
        null
    }
}

internal fun ModelConnectionFieldsBinding.modelListStatus(text: String, color: Int) {
    modelsStatus.visibility = View.VISIBLE
    SettingsStatus.show(modelsStatus, text, color)
}
