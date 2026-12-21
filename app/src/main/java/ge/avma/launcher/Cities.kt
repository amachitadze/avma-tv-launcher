package ge.avma.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.TimeZone

/** A city shown on the launcher: name, coordinates (for weather) and time zone (for the clock). */
data class City(val name: String, val lat: Double, val lon: Double, val tz: String) {
    fun toJson(): String = JSONObject().put("name", name).put("lat", lat).put("lon", lon).put("tz", tz).toString()

    companion object {
        val DEFAULTS = listOf(
            City("ვიტორია-გასტეისი", 42.8467, -2.6716, "Europe/Madrid"),
            City("ქუთაისი", 42.2679, 42.7180, "Asia/Tbilisi"),
        )

        fun load(ctx: Context, slot: Int): City {
            val s = ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE).getString("city$slot", null)
                ?: return DEFAULTS[slot]
            return try {
                val j = JSONObject(s)
                City(j.getString("name"), j.getDouble("lat"), j.getDouble("lon"), j.getString("tz"))
            } catch (e: Exception) {
                DEFAULTS[slot]
            }
        }

        fun save(ctx: Context, slot: Int, c: City) {
            ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE).edit().putString("city$slot", c.toJson()).apply()
        }

        fun validTz(id: String) = TimeZone.getAvailableIDs().contains(id)

        /**
         * Search with Open-Meteo geocoding. Input: "City" or "City, XX" (XX = two-letter country code,
         * e.g. "Madrid, ES"). Latin letters work best; Georgian names work for the big cities.
         */
        fun search(query: String): JSONArray {
            val name = query.substringBefore(',').trim()
            val cc = query.substringAfter(',', "").trim().uppercase()
            val out = JSONArray()
            if (name.length < 2 || name.length > 60) return out
            val url = "https://geocoding-api.open-meteo.com/v1/search?count=6&language=ka&format=json&name=" +
                URLEncoder.encode(name, "UTF-8") + if (cc.length == 2) "&countryCode=$cc" else ""
            val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000 }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val res = JSONObject(body).optJSONArray("results") ?: return out
            for (i in 0 until res.length()) {
                val r = res.getJSONObject(i)
                val tz = r.optString("timezone")
                if (!validTz(tz)) continue
                out.put(
                    JSONObject().put("name", r.optString("name")).put("admin", r.optString("admin1"))
                        .put("country", r.optString("country")).put("lat", r.getDouble("latitude"))
                        .put("lon", r.getDouble("longitude")).put("tz", tz),
                )
            }
            return out
        }
    }
}
