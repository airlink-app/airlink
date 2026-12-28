package com.airlink.files

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.airlink.core.Msg
import com.airlink.core.copyAndHash
import com.airlink.core.safeFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

data class SourceFile(val uri: Uri, val name: String, val mime: String, val size: Long?)

/** A file ready to send. [staged] is set only when the source could not be read by descriptor. */
data class Prepared(val source: SourceFile, val size: Long, val staged: File?)

class FileStore(private val context: Context) {
    private val resolver = context.contentResolver

    suspend fun describe(uri: Uri): SourceFile = withContext(Dispatchers.IO) {
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    name = it.getString(0)
                    if (!it.isNull(1)) size = it.getLong(1)
                }
            }
        }
        val mime = runCatching { resolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
        var finalName = safeFileName(name ?: uri.lastPathSegment ?: "file")
        if (name == null && '.' !in finalName) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { finalName += ".$it" }
        }
        SourceFile(uri, finalName, mime, size)
    }

    /** Only looks up the size, so sending can start without reading the file first. */
    suspend fun prepare(source: SourceFile): Prepared = withContext(Dispatchers.IO) {
        val size = resolver.openFileDescriptor(source.uri, "r")?.use { it.statSize }
            ?: throw IOException("Cannot open file")
        if (size >= 0) return@withContext Prepared(source, size, null)
        // Pipes and some cloud providers report no size. Copy those once so Nearby gets a real file.
        val staged = File(context.cacheDir, "send-${UUID.randomUUID()}")
        val job = coroutineContext
        try {
            val copy = resolver.openInputStream(source.uri)?.use { input ->
                staged.outputStream().use { copyAndHash(input, it) { job.ensureActive() } }
            } ?: throw IOException("Cannot read file")
            Prepared(source, copy.size, staged)
        } catch (e: Throwable) {
            staged.delete()
            throw e
        }
    }

    /** Runs alongside the transfer. */
    suspend fun hash(file: Prepared): String = withContext(Dispatchers.IO) {
        val job = coroutineContext
        val input = file.staged?.inputStream() ?: resolver.openInputStream(file.source.uri)
            ?: throw IOException("Cannot read file")
        input.use { stream -> copyAndHash(stream) { job.ensureActive() }.sha256 }
    }

    fun openForSend(file: Prepared): ParcelFileDescriptor =
        file.staged?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
            ?: resolver.openFileDescriptor(file.source.uri, "r")
            ?: throw IOException("Cannot open file")

    fun hasSpaceFor(bytes: Long): Boolean =
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes > bytes + 50L * 1024 * 1024

    /**
     * Copies the received payload into a hidden (pending) entry in Downloads/AirLink and publishes it
     * only if size and SHA-256 match. MediaStore renames duplicates, so nothing is overwritten.
     */
    suspend fun verifyAndPublish(payload: Uri, expected: Msg.Item, sha256: String): Uri? = withContext(Dispatchers.IO) {
        val name = safeFileName(expected.name)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/AirLink")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        var published = false
        val job = coroutineContext
        try {
            if (target != null) {
                val digest = resolver.openInputStream(payload)!!.use { input ->
                    resolver.openOutputStream(target)!!.use { copyAndHash(input, it) { job.ensureActive() } }
                }
                if (digest.size == expected.size && digest.sha256 == sha256) {
                    val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    published = resolver.update(target, done, null, null) == 1
                }
            }
        } finally {
            if (!published && target != null) resolver.delete(target, null, null)
            discard(payload)
        }
        if (published) target else null
    }

    fun exists(location: String): Boolean =
        runCatching { resolver.openInputStream(Uri.parse(location))?.use { true } == true }.getOrDefault(false)

    fun discard(payload: Uri) {
        runCatching { resolver.delete(payload, null, null) }
    }

    /** A copy of the installed app, so it can be sent to another phone offline. */
    suspend fun appPackage(): Uri = withContext(Dispatchers.IO) {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val copy = File(context.cacheDir, "AirLink-${info.versionName}.apk")
        File(context.applicationInfo.sourceDir).copyTo(copy, overwrite = true)
        Uri.fromFile(copy)
    }

    fun clearStaging() {
        context.cacheDir.listFiles { f -> f.name.startsWith("send-") }?.forEach { it.delete() }
    }
}
