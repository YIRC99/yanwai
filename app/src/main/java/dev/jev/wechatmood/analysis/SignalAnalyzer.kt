package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import kotlinx.coroutines.*
import dev.jev.wechatmood.hook.NativeVoiceBridge
import dev.jev.wechatmood.voice.VoicePreparation
import java.util.concurrent.ConcurrentHashMap

object SignalAnalyzer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = JevHttpClient()
    private val llmClient = dev.jev.wechatmood.reply.ReplyHttpClient()
    private class Stage(@Volatile var text: String) {
        @Volatile var emotion: Mood? = null
    }
    internal val sessions = AnalysisSessionStore()
    private val stages = ConcurrentHashMap<String, Stage>()
    private val queue = AnalysisQueue(scope, ModulePrefs::canAnalyze, { input ->
        ModulePrefs.requestReload()
        analyze(input) {
            ModulePrefs.requestReload()
            ModulePrefs.canAnalyze(input)
        }
    }, onComplete = { mood ->
        MoodLog.i("聊天解读完成：${mood.label}；intentFailed=${mood.intentFailed}")
        ModulePrefs.report(if (mood.intentFailed) "JEV 情绪已完成，意图解读未完成" else "${ModulePrefs.analysisSettings()?.emotion?.source?.label}分析完成，已缓存 ${MoodStore.size()} 条")
    }, onFailure = { error ->
        MoodLog.e("分析失败：${error.message}")
        ModulePrefs.report("分析失败：${error.message}")
    })
    fun failure(key: String): String? = queue.failure(key)
    fun retryFailure(key: String) { MoodStore.retryIntent(key); queue.retryFailure(key); NativeVoiceBridge.retryFailures() }
    fun progress(key: String): String? = stages[key]?.text
    fun partialMood(key: String): Mood? = stages[key]?.emotion
    fun reconcile(visibleKeys: Set<String>, talker: String?) =
        if (talker == null) queue.cancelAll() else queue.reconcile(visibleKeys, talker)
    fun cancelConversation(talker: String) { queue.cancelConversation(talker); sessions.invalidateConversation(talker) }
    fun cancelAll() = queue.cancelAll()
    fun resetSettings() { queue.resetSettings(); stages.clear(); sessions.clear() }

    fun submit(input: AnalysisInput, stillVisible: () -> Boolean = { true }): String? {
        if (!ModulePrefs.canAnalyze(input)) return null
        if (MessagePolicy.textOrNull(input.text) == null) return null
        val key = input.key
        queue.submit(input, stillVisible)
        return key
    }

    suspend fun requestMood(text: String, context: List<ContextMessage> = emptyList(),
        speaker: String = "对方"): Mood {
        val snapshot = requireNotNull(ModulePrefs.analysisSettings()) { "设置尚未连接" }
        return AnalysisRouter.analyze(AnalysisInput(text, "sample", context, speaker = speaker), snapshot,
            { client.exchangeSuspending(it, snapshot.api) }, { settings, payload -> llmClient.request(settings, payload, parse = { it }) })
    }

    private suspend fun analyze(input: AnalysisInput, shouldContinue: () -> Boolean = { true }): Mood = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        // Keep both rounds on the same endpoint and credential, even if settings change mid-request.
        val snapshot = requireNotNull(ModulePrefs.analysisSettings()) { "设置尚未连接" }
        val settings = snapshot.api
        fun active(): Boolean { job.ensureActive(); return shouldContinue() && ModulePrefs.analysisSettings()?.sameAnalysis(snapshot) == true }
        check(snapshot.canAnalyze) { "请先配置所选分析模型" }
        if (!active()) throw CancellationException("分析已关闭或配置已改变")
        val verifiedAccount = dev.jev.wechatmood.hook.ReplyDatabaseHistory.matchesAnalysisAccount(input)
        if (verifiedAccount) {
            val cached = AnalysisResultCache.find(input, snapshot)
            if (!active()) throw CancellationException("分析已关闭或配置已改变")
            if (cached != null) return@withContext cached
        } else MoodLog.i("ANALYSIS_CACHE_ACCOUNT_UNVERIFIED 当前消息账号未核对，暂用内存缓存")
        val stage = Stage("正在分析…")
        stages[input.key] = stage
        try {
            val total = input.context.count { it.voice != null } + if (input.voice != null) 1 else 0
            var completed = 0
            val prepared = VoicePreparation.analysis(input) { source ->
                job.ensureActive()
                if (!active()) throw CancellationException("分析已关闭或配置已改变")
                stage.text = "正在转写语音 ${++completed}/$total…"
                NativeVoiceBridge.transcribe(source, shouldContinue)
            }
            stage.text = "正在分析…"
            val memory = if (verifiedAccount) dev.jev.wechatmood.memory.HostMemory.analysis(prepared) else null
            val turn = memory?.turn
            val usage = dev.jev.wechatmood.usage.UsageScope.host(input.accountScope.takeIf { verifiedAccount },
                prepared.talker, "意图分析").recorder()
            val jev = JevHttpClient(recordUsage = usage)
            val interpreter = dev.jev.wechatmood.reply.ReplyHttpClient(recordUsage = usage)
            val isLlmEmotion = snapshot.emotion.source == EmotionSource.LLM
            val route = if (isLlmEmotion) "llm_emotion" else "intent"
            val systemPrompt = if (isLlmEmotion) LlmEmotionProtocol.SYSTEM_PROMPT else IntentProtocol.SYSTEM_PROMPT
            val mood = AnalysisRouter.analyze(prepared, snapshot,
                { payload ->
                    payload.optJSONObject("state")?.let { turn?.addContext(it) }
                    jev.exchangeSuspending(payload, settings)
                },
                { config, _ ->
                    exchangeWithSession(prepared, config, route, systemPrompt, turn) { cfg, payload ->
                        interpreter.request(cfg, payload, parse = { it }, decorateMemory = false)
                    }
                }, ::active,
                { emotion ->
                    stage.text = emotion.detail.substringAfter('\n') + "\n智能分析中…"
                    stage.emotion = emotion.copy(detail = emotion.detail + "\n智能分析中…")
                })
            val note = buildString {
                if (input.voice != null) append("\n\n语音转写：${prepared.text}\n（仅根据转写文字分析）")
                if (prepared.coverage.unavailableVoice > 0) append("\n前文有 ${prepared.coverage.unavailableVoice} 条语音未能转写，分析依据不完整。")
            }
            val result = mood.copy(detail = mood.detail + note)
            if (!active()) throw CancellationException("分析已关闭或配置已改变")
            if (verifiedAccount && !result.intentFailed && result.todo != null &&
                prepared.messageId > 0 && prepared.speaker != "我") {
                val contactName = dev.jev.wechatmood.hook.ReplyDatabaseHistory
                    .contactLabel(prepared.accountScope, prepared.talker).orEmpty()
                dev.jev.wechatmood.todo.HostTodos.report(prepared, result.todo, contactName)
            }
            if (verifiedAccount && !result.intentFailed) {
                AnalysisResultCache.save(input, snapshot, result, AnalysisState.build(prepared).toString())
            }
            result
        } catch (e: org.json.JSONException) {
            throw IllegalStateException("模型返回不完整，本次不显示判断")
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(if (input.voice != null) "语音转写过长或分析返回不完整，本次不显示判断" else "模型返回不完整，本次不显示判断")
        } finally {
            stages.remove(input.key, stage)
        }
    }

    internal suspend fun exchangeWithSession(
        input: AnalysisInput,
        config: dev.jev.wechatmood.reply.ReplySettings,
        route: String,
        systemPrompt: String,
        memory: dev.jev.wechatmood.memory.MemoryTurn?,
        send: suspend (dev.jev.wechatmood.reply.ReplySettings, org.json.JSONObject) -> String,
    ): String {
        val key = sessions.keyFor(config, route, input, memory)
        val firstAttempt = sessions.prepare(key, input, config, systemPrompt, memory)
        fun validate(body: String) {
            if (route == "llm_emotion") LlmEmotionProtocol.parse(body) else IntentProtocol.parse(body)
        }
        return try {
            val body = send(config, firstAttempt.payload)
            validate(body)
            sessions.commit(firstAttempt, body)
            body
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!firstAttempt.isContinuation) throw e
            sessions.invalidate(key)
            val fallback = sessions.prepare(key, input, config, systemPrompt, memory, allowContinuation = false)
            val body = send(config, fallback.payload)
            validate(body)
            sessions.commit(fallback, body)
            body
        }
    }

}
