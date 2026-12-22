package com.phonecam

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private const val RELEASE = "https://api.github.com/repos/arpit081/phonecam/releases/latest"
const val DOWNLOAD = "https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.apk"

/** Compares versions like "1.1" or "v1.10" number by number. */
fun isNewer(latest: String, current: String): Boolean {
    fun numbers(version: String) = Regex("\\d+").findAll(version).map { it.value.toInt() }.toList()
    val (a, b) = numbers(latest) to numbers(current)
    val differing = (0 until maxOf(a.size, b.size)).firstOrNull { a.getOrElse(it) { 0 } != b.getOrElse(it) { 0 } } ?: return false
    return a.getOrElse(differing) { 0 } > b.getOrElse(differing) { 0 }
}

/** Asks GitHub for the newest release; returns its version if it is newer and has the app, or null. */
fun findUpdate(current: String): String? {
    val connection = URL(RELEASE).openConnection() as HttpURLConnection
    connection.connectTimeout = 10_000
    connection.readTimeout = 10_000
    connection.setRequestProperty("User-Agent", "PhoneCam")
    val release = try {
        JSONObject(connection.inputStream.bufferedReader().readText())
    } finally {
        connection.disconnect()
    }
    val files = release.getJSONArray("assets")
    val hasApp = (0 until files.length()).any { files.getJSONObject(it).getString("name") == "PhoneCam.apk" }
    return release.getString("tag_name").takeIf { hasApp && isNewer(it, current) }
}
