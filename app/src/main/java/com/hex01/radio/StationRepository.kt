package com.hex01.radio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class Track(val title: String = "", val artist: String = "", val artwork: Bitmap? = null) {
    val display: String get() = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" — ")
}

/** Called on Dispatchers.IO. Status polls never open an audio stream/listener connection. */
class StationRepository {
    private var artworkUrl = ""
    private var artwork: Bitmap? = null

    fun status(): StationStatus = StationProtocol.parseStatus(
        fetch("${StationProtocol.WEBSITE}status.txt?t=${System.currentTimeMillis()}", 1024)
            .toString(Charsets.UTF_8)
    )

    fun track(): Track {
        val json = JSONObject(
            fetch("${StationProtocol.WEBSITE}nowplaying.json?t=${System.currentTimeMillis()}", 64 * 1024)
                .toString(Charsets.UTF_8)
        )
        val path = json.optString("art").takeUnless { it == "null" }.orEmpty()
        val url = if (path.isBlank()) "" else {
            val resolved = URI(StationProtocol.WEBSITE).resolve(path)
            if (resolved.scheme != "https") "" else
                Uri.parse(resolved.toString()).buildUpon()
                    .appendQueryParameter("v", json.optString("v")).build().toString()
        }
        if (url != artworkUrl) {
            // Clear old art first; a failed download should not show the previous track's cover.
            artwork = null
            artworkUrl = ""
            if (url.isNotEmpty()) {
                try {
                    val bytes = fetch(url, 4 * 1024 * 1024)
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    options.inSampleSize = 1
                    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 512) {
                        options.inSampleSize *= 2
                    }
                    options.inJustDecodeBounds = false
                    artwork = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    if (artwork != null) artworkUrl = url
                } catch (_: IOException) {
                    // Track text remains useful if the artwork endpoint is temporarily unavailable.
                }
            }
        }
        return Track(
            json.optString("title").take(500),
            json.optString("artist").take(500),
            artwork
        )
    }

    private fun fetch(url: String, limit: Int): ByteArray {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("User-Agent", "0hex01-Radio-Android/1.0")
            if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
            return connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > limit) throw IOException("Response too large")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }
}
