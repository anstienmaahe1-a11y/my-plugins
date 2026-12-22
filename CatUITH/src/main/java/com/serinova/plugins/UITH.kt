package com.oasisvee.catuith

import android.content.Context
import android.util.Base64
import com.aliucord.Utils
import com.aliucord.annotations.AliucordPlugin
import com.aliucord.api.CommandsAPI
import com.aliucord.entities.Plugin
import com.discord.api.commands.ApplicationCommandType
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

@AliucordPlugin
class CatUITH : Plugin() {

    companion object {
        const val KEY_HOST = "uploadHost"
        const val KEY_USERHASH = "catboxUserhash"
        const val KEY_LITTERBOX_TIME = "litterboxTime"
        const val KEY_STREAMABLE_EMAIL = "streamableEmail"
        const val KEY_STREAMABLE_PASSWORD = "streamablePassword"
        const val KEY_TIMEOUT_SECONDS = "uploadTimeout"
        const val KEY_MAX_HISTORY = "maxHistory"
        const val KEY_HISTORY = "uploadHistory"
        const val KEY_ALBUM_ACTIVE = "albumActive"
        const val KEY_ALBUM_FILES = "albumFiles"

        private const val CATBOX_API = "https://catbox.moe/user/api.php"
        private const val LITTERBOX_API = "https://litterbox.catbox.moe/resources/internals/api.php"
        private const val STREAMABLE_UPLOAD_API = "https://streamable.com"
    }

    override fun start(context: Context) {
        val options = listOf(
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "file",
                "Absolute path to a local file to upload"
            ),
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "host",
                "Host to use: catbox, litterbox, or streamable"
            ),
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "action",
                "album, finishalb, cancelalb, history, clearhistory, or reset"
            ),
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "userhash",
                "Optional Catbox account userhash"
            ),
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "time",
                "Litterbox expiry: 1h, 12h, 24h, or 72h"
            ),
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "streamable_email",
                "Streamable account email"
            ),
            Utils.createCommandOption(
                ApplicationCommandType.STRING,
                "streamable_password",
                "Streamable account password"
            )
        )

        commands.registerCommand(
            "cuith",
            "Upload files to Catbox, Litterbox, or Streamable",
            options
        ) { ctx ->
            ctx.getString("userhash")?.let {
                settings.setString(KEY_USERHASH, it.trim())
            }
            ctx.getString("time")?.trim()?.lowercase()?.let { time ->
                if (time in setOf("1h", "12h", "24h", "72h")) {
                    settings.setString(KEY_LITTERBOX_TIME, time)
                }
            }
            ctx.getString("streamable_email")?.let {
                settings.setString(KEY_STREAMABLE_EMAIL, it.trim())
            }
            ctx.getString("streamable_password")?.let {
                settings.setString(KEY_STREAMABLE_PASSWORD, it)
            }

            val hostOverride = ctx.getString("host")?.trim()?.lowercase()
            if (hostOverride in setOf("catbox", "litterbox", "streamable")) {
                settings.setString(KEY_HOST, hostOverride!!)
            }

            when (val action = ctx.getString("action")?.trim()?.lowercase()) {
                "album" -> {
                    settings.setBool(KEY_ALBUM_ACTIVE, true)
                    settings.setString(KEY_ALBUM_FILES, "[]")
                    return@registerCommand CommandsAPI.CommandResult(
                        "Album mode started for Catbox uploads.",
                        null,
                        false
                    )
                }
                "cancelalb" -> {
                    settings.setBool(KEY_ALBUM_ACTIVE, false)
                    settings.setString(KEY_ALBUM_FILES, "[]")
                    return@registerCommand CommandsAPI.CommandResult(
                        "Album mode cancelled.",
                        null,
                        false
                    )
                }
                "finishalb" -> return@registerCommand finishAlbum()
                "history" -> return@registerCommand CommandsAPI.CommandResult(
                    formatHistory(),
                    null,
                    false
                )
                "clearhistory" -> {
                    settings.setString(KEY_HISTORY, "[]")
                    return@registerCommand CommandsAPI.CommandResult(
                        "Upload history cleared.",
                        null,
                        false
                    )
                }
                "reset" -> {
                    resetDefaults()
                    return@registerCommand CommandsAPI.CommandResult(
                        "CatUITH settings reset to defaults.",
                        null,
                        false
                    )
                }
                null, "" -> Unit
                else -> return@registerCommand CommandsAPI.CommandResult(
                    "Unknown action `$action`. Use album, finishalb, cancelalb, history, clearhistory, or reset.",
                    null,
                    false
                )
            }

            val filePath = ctx.getString("file")
            if (filePath.isNullOrBlank()) {
                val activeHost = settings.getString(KEY_HOST, "catbox")
                return@registerCommand CommandsAPI.CommandResult(
                    "Active host: `$activeHost`. Pass `file` to upload or `action` to manage albums/history.",
                    null,
                    false
                )
            }

            val file = File(filePath)
            if (!file.exists() || !file.isFile) {
                return@registerCommand CommandsAPI.CommandResult(
                    "File not found: `$filePath`",
                    null,
                    false
                )
            }

            val activeHost = hostOverride ?: settings.getString(KEY_HOST, "catbox")
            val mimeType = URLConnection.guessContentTypeFromName(file.name)
                ?: if (activeHost == "streamable") "video/mp4" else "application/octet-stream"

            return@registerCommand try {
                val uploadedUrl = when (activeHost) {
                    "streamable" -> {
                        require(mimeType.startsWith("video/")) {
                            "Streamable only accepts video files (detected `$mimeType`)."
                        }
                        uploadToStreamable(file, mimeType)
                    }
                    "litterbox" -> uploadToLitterbox(file, mimeType)
                    else -> {
                        val url = uploadToCatbox(file, mimeType)
                        if (settings.getBool(KEY_ALBUM_ACTIVE, false)) {
                            appendAlbumFile(url.substringAfterLast('/'))
                        }
                        url
                    }
                }
                saveHistory(uploadedUrl)
                CommandsAPI.CommandResult(uploadedUrl, null, true)
            } catch (e: Exception) {
                CommandsAPI.CommandResult(
                    "Upload failed: ${e.message ?: e::class.java.simpleName}",
                    null,
                    false
                )
            }
        }
    }

    override fun stop(context: Context) {
        commands.unregisterAll()
    }

    private fun timeoutMs(): Int {
        val seconds = settings.getLong(KEY_TIMEOUT_SECONDS, 120L).coerceAtLeast(10L)
        return TimeUnit.SECONDS.toMillis(seconds).toInt()
    }

    private fun uploadToStreamable(file: File, mimeType: String): String {
        val email = settings.getString(KEY_STREAMABLE_EMAIL, "")
        val password = settings.getString(KEY_STREAMABLE_PASSWORD, "")
        require(email.isNotBlank() && password.isNotBlank()) {
            "Set `streamable_email` and `streamable_password` first."
        }

        val credentials = "$email:$password".toByteArray(Charsets.UTF_8)
        val authHeader = "Basic " + Base64.encodeToString(credentials, Base64.NO_WRAP)

        val body = postMultipart(
            endpoint = STREAMABLE_UPLOAD_API,
            fields = emptyMap(),
            fileField = "file",
            file = file,
            mimeType = mimeType,
            headers = mapOf("Authorization" to authHeader)
        )
        val shortcode = JSONObject(body).getString("shortcode")
        return "https://streamable.com"
    }

    private fun uploadToCatbox(file: File, mimeType: String): String {
        val fields = linkedMapOf("reqtype" to "fileupload")
        val userhash = settings.getString(KEY_USERHASH, "")
        if (userhash.isNotBlank()) {
            fields["userhash"] = userhash
        }
        return postMultipart(
            endpoint = CATBOX_API,
            fields = fields,
            fileField = "fileToUpload",
            file = file,
            mimeType = mimeType
        ).trim()
    }

    private fun uploadToLitterbox(file: File, mimeType: String): String {
        val retention = settings.getString(KEY_LITTERBOX_TIME, "24h")
        val fields = linkedMapOf(
out.writeBytes("Content-Type: $mimeType$crlf$crlf")
BufferedInputStream(FileInputStream(file)).use { input ->
val buffer = ByteArray(64 * 1024)
while (true) {
val read = input.read(buffer)
if (read == -1) break
out.write(buffer, 0, read)
}
}
out.writeBytes("$crlf--$boundary--$crlf")
out.flush()
}
readResponse(conn)
} finally {
conn.disconnect()
}
}
private fun readResponse(conn: HttpURLConnection): String {
val code = conn.responseCode
val stream = if (code in 200..299) conn.inputStream else conn.errorStream
val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
if (code !in 200..299) {
throw IllegalStateException("HTTP $code: $text")
}
return text
}
private fun appendAlbumFile(fileName: String) {
val arr = JSONArray(settings.getString(KEY_ALBUM_FILES, "[]"))
arr.put(fileName)
settings.setString(KEY_ALBUM_FILES, arr.toString())
}
private fun saveHistory(url: String) {
val max = settings.getInt(KEY_MAX_HISTORY, 50)
if (max <= 0) return
val existing = JSONArray(settings.getString(KEY_HISTORY, "[]"))
val updated = JSONArray().apply { put(url) }
for (i in 0 until existing.length()) {
if (updated.length() >= max) break
updated.put(existing.getString(i))
}
settings.setString(KEY_HISTORY, updated.toString())
}
private fun formatHistory(): String {
val arr = JSONArray(settings.getString(KEY_HISTORY, "[]"))
if (arr.length() == 0) return "No uploads recorded yet."
return (0 until arr.length()).joinToString("\n") { "${it + 1}. ${arr.getString(it)}" }
}
private fun resetDefaults() {
settings.setString(KEY_HOST, "catbox")
settings.remove(KEY_USERHASH)
settings.setString(KEY_LITTERBOX_TIME, "24h")
settings.remove(KEY_STREAMABLE_EMAIL)
settings.remove(KEY_STREAMABLE_PASSWORD)
settings.setLong(KEY_TIMEOUT_SECONDS, 120L)
settings.setInt(KEY_MAX_HISTORY, 50)
settings.setBool(KEY_ALBUM_ACTIVE, false)
settings.setString(KEY_ALBUM_FILES, "[]")
}
            }
