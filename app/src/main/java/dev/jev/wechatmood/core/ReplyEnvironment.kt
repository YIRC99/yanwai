package dev.jev.wechatmood.core

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.location.LocationManagerCompat
import dev.jev.wechatmood.reply.NearbyWeather
import dev.jev.wechatmood.reply.ReplyAmbient
import dev.jev.wechatmood.ui.ReplyWeatherRefreshActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Only refresh() accesses location, from the app's visible activity. The IPC path reads a snapshot. */
object ReplyEnvironment {
    private const val FILE = "reply_environment"
    private const val WEATHER_INTERVAL = 15 * 60_000L
    private val refreshLock = Mutex()
    private val client by lazy { HttpClients.shared.newBuilder().callTimeout(8, TimeUnit.SECONDS).build() }

    fun permitted(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun load(ctx: Context): LocalArea {
        val json = prefs(ctx).getString("area", null) ?: return LocalArea()
        return runCatching { LocalArea.decode(JSONObject(json)) }.getOrDefault(LocalArea())
    }

    fun snapshot(context: Context): ReplyAmbient {
        if (!permitted(context)) {
            val stored = prefs(context)
            if (stored.contains("area")) stored.edit().remove("area").apply()
            return ReplyAmbient()
        }
        return load(context).ambient.fresh(System.currentTimeMillis())
    }

    fun bundle(context: Context): Bundle {
        val data = snapshot(context)
        return Bundle().apply {
            putString("city", data.city)
            putLong("located_at", data.locatedAt)
            data.weather?.let { putString("weather", it.encode().toString()) }
            val now = System.currentTimeMillis()
            if (permitted(context) && data.weather == null && mayRefreshFromChat(context, now)) {
                val intent = Intent(context, ReplyWeatherRefreshActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                putParcelable("refresh_weather", PendingIntent.getActivity(context, 31, intent, PendingIntent.FLAG_IMMUTABLE))
            }
        }
    }

    private fun mayRefreshFromChat(ctx: Context, now: Long) =
        now - prefs(ctx).getLong("chat_attempt", 0) !in 0 until 10 * 60_000L

    @Synchronized fun beginChatRefresh(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (!permitted(ctx) || snapshot(ctx).weather != null || !mayRefreshFromChat(ctx, now)) return false
        prefs(ctx).edit().putLong("chat_attempt", now).apply()
        return true
    }

    fun fromBundle(bundle: Bundle?): ReplyAmbient {
        if (bundle == null) return ReplyAmbient()
        val weather = bundle.getString("weather")?.let { runCatching { NearbyWeather.decode(JSONObject(it)) }.getOrNull() }
        return ReplyAmbient(bundle.getString("city").orEmpty(), bundle.getLong("located_at"), weather)
            .fresh(System.currentTimeMillis())
    }

    suspend fun refresh(ctx: Context): Boolean = refreshLock.withLock {
        if (!permitted(ctx)) return@withLock false
        val fix = position(ctx) ?: return@withLock false
        val now = System.currentTimeMillis()
        val age = (SystemClock.elapsedRealtime() - TimeUnit.NANOSECONDS.toMillis(fix.elapsedRealtimeNanos))
        if (age !in 0..5 * 60_000L) return@withLock false
        var area = load(ctx).at(fix.latitude, fix.longitude, now - age)
        fun save() {
            if (permitted(ctx)) prefs(ctx).edit().putString("area", area.encode().toString()).apply()
        }
        save() // Invalidate the old city immediately, even if a new network lookup fails.
        coroutineScope {
            if (area.ambient.city.isEmpty()) launch {
                val city = cityName(ctx, area.lat, area.lon)
                ensureActive()
                area = area.copy(ambient = area.ambient.copy(city = city))
                save()
            }
            val cached = area.ambient.weather
            if ((cached == null || now - cached.time !in 0 until WEATHER_INTERVAL) &&
                now - area.attemptedAt !in 0 until 60_000L) {
                area = area.copy(attemptedAt = now)
                save()
                val weather = fetchWeather(area.lat, area.lon)
                ensureActive()
                if (weather != null) {
                    area = area.copy(ambient = area.ambient.copy(weather = weather))
                    save()
                }
            }
        }
        val current = area.ambient.fresh(System.currentTimeMillis())
        current.city.isNotBlank() || current.weather != null
    }

    @SuppressLint("MissingPermission")
    private suspend fun position(ctx: Context): Location? {
        val manager = ctx.getSystemService(LocationManager::class.java) ?: return null
        val providers = listOf("fused", LocationManager.NETWORK_PROVIDER).filter {
            runCatching { manager.isProviderEnabled(it) }.getOrDefault(false)
        }
        val recent = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.elapsedRealtimeNanos }
        if (recent != null && SystemClock.elapsedRealtime() - TimeUnit.NANOSECONDS.toMillis(recent.elapsedRealtimeNanos) in 0..60_000L)
            return recent
        for (provider in providers) {
            val fix = withTimeoutOrNull(6_000L) {
                suspendCancellableCoroutine<Location?> { result ->
                    val signal = CancellationSignal()
                    result.invokeOnCancellation { signal.cancel() }
                    try {
                        LocationManagerCompat.getCurrentLocation(manager, provider, signal, ctx.mainExecutor) {
                            result.resume(it)
                        }
                    } catch (_: RuntimeException) { result.resume(null) }
                }
            }
            if (fix != null) return fix
        }
        return recent
    }

    @Suppress("DEPRECATION")
    private suspend fun cityName(ctx: Context, lat: Double, lon: Double): String {
        if (!Geocoder.isPresent()) return ""
        val service = Geocoder(ctx, Locale.getDefault())
        val address = withTimeoutOrNull(5_000L) {
            try {
                if (Build.VERSION.SDK_INT >= 33) suspendCancellableCoroutine<Address?> { result ->
                    service.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) { result.resume(addresses.firstOrNull()) }
                        override fun onError(errorMessage: String?) { result.resume(null) }
                    })
                } else runInterruptible(Dispatchers.IO) { service.getFromLocation(lat, lon, 1)?.firstOrNull() }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        return address?.let { listOf(it.locality, it.subAdminArea, it.adminArea?.takeIf { name -> name.endsWith("市") })
            .firstOrNull { name -> !name.isNullOrBlank() } }.orEmpty().take(80)
    }

    private suspend fun fetchWeather(lat: Double, lon: Double): NearbyWeather? = suspendCancellableCoroutine { result ->
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code&timeformat=unixtime"
        val call = client.newCall(Request.Builder().url(url).build())
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { result.resume(null) }
            override fun onResponse(call: Call, response: Response) {
                result.resume(runCatching {
                    response.use { if (it.isSuccessful) it.body?.string()?.let(NearbyWeather::fromForecast) else null }
                }.getOrNull())
            }
        })
    }
}

internal data class LocalArea(val lat: Double = Double.NaN, val lon: Double = Double.NaN,
    val ambient: ReplyAmbient = ReplyAmbient(), val attemptedAt: Long = 0) {
    fun at(latitude: Double, longitude: Double, time: Long): LocalArea {
        val gridLat = (latitude * 10).roundToInt() / 10.0
        val gridLon = (longitude * 10).roundToInt() / 10.0
        if (lat != gridLat || lon != gridLon) return LocalArea(gridLat, gridLon, ReplyAmbient(locatedAt = time))
        return copy(ambient = ambient.copy(locatedAt = time))
    }
    fun encode(): JSONObject = JSONObject().put("latitude", lat).put("longitude", lon)
        .put("city", ambient.city).put("time", ambient.locatedAt).put("weather", ambient.weather?.encode())
        .put("attempt", attemptedAt)

    companion object {
        fun decode(json: JSONObject) = LocalArea(json.getDouble("latitude"), json.getDouble("longitude"),
            ReplyAmbient(json.optString("city"), json.getLong("time"), json.optJSONObject("weather")?.let(NearbyWeather::decode)),
            json.optLong("attempt"))
    }
}
