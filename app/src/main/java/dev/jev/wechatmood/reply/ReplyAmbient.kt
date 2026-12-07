package dev.jev.wechatmood.reply

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Current conditions near the speaker, estimated by Open-Meteo, never the contact's weather. */
data class NearbyWeather(val time: Long, val temperatureC: Double, val code: Int) {
    val condition: String? get() = when (code) {
        0 -> "晴"; 1 -> "大部晴朗"; 2 -> "局部多云"; 3 -> "阴"
        45, 48 -> "雾"; 51, 53, 55 -> "毛毛雨"; 56, 57 -> "冻毛毛雨"
        61 -> "小雨"; 63 -> "中雨"; 65 -> "大雨"; 66, 67 -> "冻雨"
        71 -> "小雪"; 73 -> "中雪"; 75 -> "大雪"; 77 -> "雪粒"
        80, 81, 82 -> "阵雨"; 85, 86 -> "阵雪"; 95 -> "雷暴"; 96, 99 -> "雷暴伴冰雹"
        else -> null
    }
    val description get() = listOfNotNull(condition, "${temperatureC.roundToInt()}°C").joinToString(" · ")

    fun encode() = JSONObject().put("time", time).put("temperature", temperatureC).put("code", code)
    companion object {
        fun decode(data: JSONObject): NearbyWeather? {
            val time = data.optLong("time")
            val temp = data.optDouble("temperature")
            return if (time > 0 && temp.isFinite() && temp in -100.0..70.0)
                NearbyWeather(time, temp, data.optInt("code", -1)) else null
        }
        fun fromForecast(body: String): NearbyWeather? {
            val json = JSONObject(body).optJSONObject("current") ?: return null
            val seconds = json.optLong("time")
            if (seconds !in 1..Long.MAX_VALUE / 1000) return null
            return decode(JSONObject().put("time", seconds * 1000)
                .put("temperature", json.opt("temperature_2m")).put("code", json.opt("weather_code")))
        }
    }
}

data class ReplyAmbient(val city: String = "", val locatedAt: Long = 0, val weather: NearbyWeather? = null) {
    fun fresh(now: Long): ReplyAmbient {
        if (locatedAt <= 0 || locatedAt > now || now - locatedAt >= MAX_AGE) return ReplyAmbient()
        return copy(weather = weather?.takeIf { it.time > 0 && it.time <= now && now - it.time < MAX_AGE })
    }

    fun toEvidence(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): JSONObject {
        val local = now.atZone(zone).truncatedTo(java.time.temporal.ChronoUnit.MINUTES)
        val valid = fresh(now.toEpochMilli())
        return JSONObject().put("local_time", local.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("timezone", zone.id).put("weekday", local.format(DateTimeFormatter.ofPattern("EEEE", Locale.CHINA)))
            .apply {
                if (valid.city.isNotBlank()) put("my_approximate_city", valid.city)
                if (valid.city.isNotBlank() || valid.weather != null)
                    put("my_location_as_of", Instant.ofEpochMilli(valid.locatedAt).atZone(zone)
                        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                valid.weather?.let {
                    put("my_nearby_weather", JSONObject().put("estimated_at", Instant.ofEpochMilli(it.time).atZone(zone)
                        .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).put("temperature_c", it.temperatureC)
                        .put("conditions", it.condition).put("source", "Open-Meteo"))
                }
            }
    }

    companion object { const val MAX_AGE = 60 * 60_000L }
}
