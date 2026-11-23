package dev.jev.wechatmood.reply

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One original outgoing bubble and its immediate textual antecedent. IDs stay local. */
data class VoiceSample(val id: Long, val previous: Long, val time: Long, val text: String,
    val incoming: String = "", val incomingTime: Long = 0) {
    fun encode() = JSONArray().put(id).put(previous).put(time).put(text).put(incoming).put(incomingTime)
    companion object {
        fun decode(row: JSONArray) = VoiceSample(row.getLong(0), row.getLong(1), row.getLong(2),
            row.getString(3), row.getString(4), row.getLong(5))
    }
}

data class AutomaticVoice(val since: Long = 0, val cursor: Long = 0,
    val samples: List<VoiceSample> = emptyList(), val updated: Long = 0, val attempted: Long = 0) {
    fun append(from: Long, until: Long, fresh: List<VoiceSample>): AutomaticVoice {
        if (since == 0L || cursor != from || until <= from) return this
        val accepted = fresh.filter { it.id > from && it.id <= until && it.time >= since }
            .distinctBy { it.id }.sortedBy { it.id }
        return copy(cursor = until, samples = (samples + accepted).takeLast(240))
    }

    fun ready(now: Long) = since > 0 && samples.size >= 80 &&
        (updated == 0L || now - updated >= 24 * 3_600_000L) &&
        (attempted == 0L || now - attempted >= 3_600_000L)

    fun lesson(config: ReplySettings, now: Long): VoiceLesson {
        val batch = samples.take(80)
        val runs = mutableListOf<MutableList<LessonTurn>>()
        val ends = mutableMapOf<Long, MutableList<LessonTurn>>()
        for (sample in batch) {
            val run = ends.remove(sample.previous) ?: mutableListOf<LessonTurn>().also {
                runs.add(it)
                if (sample.incoming.isNotEmpty()) it.add(LessonTurn("对方", sample.incoming, sample.incomingTime))
            }
            run.add(LessonTurn("我", sample.text, sample.time))
            ends[sample.id] = run
        }
        val turns = runs.flatMap { run -> run.mapIndexed { i, turn -> turn.copy(newTurn = i == 0) } }
        return VoiceLesson(UUID.randomUUID().toString(), now, turns.size, turns.size, config.model,
            config.endpoint, turns, autoUntil = batch.last().id)
    }

    fun encode() = JSONObject().put("since", since).put("cursor", cursor).put("updated", updated)
        .put("attempted", attempted).put("samples", JSONArray(samples.map { it.encode() }))

    companion object {
        fun decode(obj: JSONObject?): AutomaticVoice {
            if (obj == null) return AutomaticVoice()
            val rows = obj.getJSONArray("samples")
            return AutomaticVoice(obj.getLong("since"), obj.getLong("cursor"),
                (0 until rows.length()).map { VoiceSample.decode(rows.getJSONArray(it)) },
                obj.getLong("updated"), obj.getLong("attempted"))
        }
    }
}
