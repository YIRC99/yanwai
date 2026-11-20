package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.LocalArea
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ReplyAmbientTest {
    private val now = Instant.parse("2026-11-20T15:50:00Z")
    private val time = now.toEpochMilli()
    private val zone = ZoneId.of("Asia/Shanghai")
    private val rain = NearbyWeather(time - 10 * 60_000L, 16.7, 63)

    @Test fun modelReceivesLocalTimeAndOnlyCityLevelLocationWithFreshWeather() {
        val area = ReplyAmbient("上海市", time - 2_000L, rain).toEvidence(now, zone)
        assertTrue(area.getString("local_time").startsWith("2026-11-20T23:50"))
        assertEquals("星期五", area.getString("weekday"))
        assertEquals("上海市", area.getString("my_approximate_city"))
        assertEquals("中雨", area.getJSONObject("my_nearby_weather").getString("conditions"))
        assertFalse(area.toString().contains("latitude"))
        assertFalse(area.toString().contains("longitude"))
    }

    @Test fun locationAndWeatherExpireIndependentlyAndClockChangesCannotResurrectFutureFixes() {
        val stale = time - ReplyAmbient.MAX_AGE
        val oldCity = ReplyAmbient("旧城市", stale, rain).toEvidence(now, zone)
        assertFalse(oldCity.has("my_approximate_city") || oldCity.has("my_nearby_weather"))
        assertTrue(oldCity.has("local_time"))
        val oldReport = ReplyAmbient("新城市", time, rain.copy(time = stale)).toEvidence(now, zone)
        assertTrue(oldReport.has("my_approximate_city"))
        assertFalse(oldReport.has("my_nearby_weather"))
        assertEquals(ReplyAmbient(), ReplyAmbient("旧城市", time + 1, rain).fresh(time))
    }

    @Test fun travelInvalidatesPreviousCityAndWeatherBeforeEitherNetworkLookupCompletes() {
        val old = LocalArea().at(31.211, 121.444, time).copy(ambient = ReplyAmbient("上海市", time, rain))
        val same = old.at(31.224, 121.43, time + 100)
        assertEquals("上海市", same.ambient.city)
        assertEquals(rain, same.ambient.weather)
        val next = same.at(30.274, 120.16, time + 200)
        assertTrue(next.ambient.city.isEmpty())
        assertNull(next.ambient.weather)
        assertEquals(30.3, next.lat, 0.001)
        assertEquals(next, LocalArea.decode(next.encode()))
    }

    @Test fun parseOpenMeteoCurrentUsesItsTimestampAndNeverInventsACondition() {
        val body = """{"current":{"temperature_2m":16.7,"weather_code":63,"time":${rain.time / 1000}}}"""
        assertEquals(rain, NearbyWeather.fromForecast(body))
        assertNull(NearbyWeather.fromForecast("""{"current":{"time":1,"temperature_2m":null}}"""))
        assertNull(rain.copy(code = 999).condition)
    }
}
