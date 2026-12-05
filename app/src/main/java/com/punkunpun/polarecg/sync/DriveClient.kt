package com.punkunpun.polarecg.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A file in the Drive folder: its id (to download it) and its size in bytes. */
class RemoteFile(val id: String, val sizeBytes: Long)

/** A session folder in the Drive folder: its id (to upload into it) and its files by name. */
class RemoteSession(val id: String, val files: Map<String, RemoteFile>)

private const val ROOT_NAME = "PolarECG"
private const val FOLDER_TYPE = "application/vnd.google-apps.folder"

/**
 * The few Drive v3 calls the sync needs, over plain `HttpURLConnection` (no extra library). [token] is the OAuth access token
 * with the `drive.file` scope, so the app only sees the files and folders it created itself. Everything here blocks: call it
 * off the UI thread. A failed call throws [IOException] with Google's message.
 *
 * Uploads are *resumable* uploads: the file shows up in Drive only when the last byte has arrived, so an interrupted upload never
 * leaves a half file under its final name (the sync planner relies on this, `dsp/sync/SyncPlan.kt`).
 */
class DriveClient(private val token: String) {
    private fun connect(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
        }

    /** Reads the answer; throws with Google's error text unless the status is 2xx. */
    private fun HttpURLConnection.body(): String {
        val ok = responseCode in 200..299
        val text = (if (ok) inputStream else errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (!ok) throw IOException("Drive $responseCode: ${text.take(300)}")
        return text
    }

    private fun postJson(url: String, json: JSONObject): HttpURLConnection = connect(url, "POST").apply {
        doOutput = true
        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        outputStream.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
    }

    private fun q(text: String) = URLEncoder.encode(text, "UTF-8")

    /** Children of [parentId] (folders and files), all pages. */
    private fun children(parentId: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var page: String? = null
        do {
            val url = "https://www.googleapis.com/drive/v3/files?pageSize=1000&fields=${q("nextPageToken,files(id,name,mimeType,size)")}" +
                "&q=${q("'$parentId' in parents and trashed = false")}" + (page?.let { "&pageToken=${q(it)}" } ?: "")
            val answer = JSONObject(connect(url, "GET").body())
            val files: JSONArray = answer.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) out += files.getJSONObject(i)
            page = answer.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
        return out
    }

    private fun createFolder(name: String, parentId: String?): String {
        val json = JSONObject().put("name", name).put("mimeType", FOLDER_TYPE)
        if (parentId != null) json.put("parents", JSONArray().put(parentId))
        return JSONObject(postJson("https://www.googleapis.com/drive/v3/files?fields=id", json).body()).getString("id")
    }

    /** The id of the app's folder `PolarECG` (made on the first sync). Needs the app's own folder: it is the only one `drive.file` can see. */
    fun rootFolder(): String {
        val url = "https://www.googleapis.com/drive/v3/files?fields=${q("files(id)")}" +
            "&q=${q("name = '$ROOT_NAME' and mimeType = '$FOLDER_TYPE' and trashed = false")}"
        val found = JSONObject(connect(url, "GET").body()).optJSONArray("files")
        return if (found != null && found.length() > 0) found.getJSONObject(0).getString("id") else createFolder(ROOT_NAME, null)
    }

    /** The session folders of [rootId] with their files, by session name. */
    fun listSessions(rootId: String): Map<String, RemoteSession> {
        val result = linkedMapOf<String, RemoteSession>()
        for (folder in children(rootId)) {
            if (folder.optString("mimeType") != FOLDER_TYPE) continue
            val id = folder.getString("id")
            val files = children(id).filter { it.optString("mimeType") != FOLDER_TYPE }
                .associate { it.getString("name") to RemoteFile(it.getString("id"), it.optString("size", "0").toLong()) }
            result[folder.getString("name")] = RemoteSession(id, files)
        }
        return result
    }

    /** The files (not folders) directly in [folderId], by name: the label logs live in the root folder. */
    fun listFiles(folderId: String): Map<String, RemoteFile> = children(folderId).filter { it.optString("mimeType") != FOLDER_TYPE }
        .associate { it.getString("name") to RemoteFile(it.getString("id"), it.optString("size", "0").toLong()) }

    fun createSessionFolder(rootId: String, name: String): String = createFolder(name, rootId)

    /** Uploads [file] into the folder [parentId] under its own name. [onBytes] is called with the number of bytes sent since the last call. */
    fun upload(parentId: String, file: File, onBytes: (Long) -> Unit) {
        val size = file.length()
        // Step 1: say what is coming; Drive answers with the address (Location header) to send the bytes to.
        val start = connect("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id", "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Length", size.toString())
            outputStream.use {
                it.write(JSONObject().put("name", file.name).put("parents", JSONArray().put(parentId)).toString().toByteArray(Charsets.UTF_8))
            }
        }
        start.body()
        val target = start.getHeaderField("Location") ?: throw IOException("Drive gave no upload address")
        // Step 2: send the bytes in one go (a session file is a few MB at most), streamed so it is never all in memory.
        val put = connect(target, "PUT").apply {
            doOutput = true
            setFixedLengthStreamingMode(size)
            setRequestProperty("Content-Type", "application/octet-stream")
            readTimeout = 120_000
        }
        put.outputStream.use { out ->
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    onBytes(n.toLong())
                }
            }
        }
        put.body()
    }

    /** Downloads the file [fileId] into [target] (overwriting it: the caller passes a temporary file). */
    fun download(fileId: String, target: File, onBytes: (Long) -> Unit) {
        val get = connect("https://www.googleapis.com/drive/v3/files/${q(fileId)}?alt=media", "GET")
        if (get.responseCode !in 200..299) get.body() // throws with the error text
        get.inputStream.use { input ->
            target.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    onBytes(n.toLong())
                }
            }
        }
    }
}
