/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.MediaIntentReceiver
import com.google.android.gms.cast.framework.media.NotificationOptions
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setStopReceiverApplicationWhenEndingSession(true)
        .setCastMediaOptions(mediaOptions())
        .build()

    /**
     * The framework's media notification while casting. Its foreground service keeps Melo running
     * with the app closed: the phone still has to queue the next tracks and, for YouTube Music,
     * serve their audio, which a frozen background process cannot do. It also gives the system's
     * media controls (lock screen, status bar) the receiver's track.
     */
    private fun mediaOptions(): CastMediaOptions {
        val notification = NotificationOptions.Builder()
            .setActions(
                listOf(
                    MediaIntentReceiver.ACTION_SKIP_PREV,
                    MediaIntentReceiver.ACTION_TOGGLE_PLAYBACK,
                    MediaIntentReceiver.ACTION_SKIP_NEXT,
                    MediaIntentReceiver.ACTION_STOP_CASTING,
                ),
                intArrayOf(0, 1, 2),
            )
            .setTargetActivityClassName(CastNotificationTrampoline::class.java.name)
            .build()
        return CastMediaOptions.Builder()
            .setNotificationOptions(notification)
            .setMediaSessionEnabled(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Serves audio to the Cast device of the running session: files on this phone, and YouTube Music
 * streams read through the phone's own [YouTubeDataSource] (the CDN wants headers and ranged reads a
 * receiver cannot do by itself). Paths are unguessable and only tracks of the casted queue are
 * reachable; peers outside the local network are refused.
 */
@OptIn(UnstableApi::class)
internal class LocalCastServer(context: Context, private val allowedPeer: InetAddress, private val bindAddress: InetAddress) : AutoCloseable {
    private sealed interface Entry {
        data class File(val uri: Uri) : Entry
        data class YouTube(val uri: Uri, val cacheKey: String?) : Entry
        data class Remote(val url: String, val type: String) : Entry
    }

    /** What a YouTube entry turned out to be the first time it was opened. */
    private data class Info(val length: Long, val type: String)

    private val app = context.applicationContext
    private val files = ConcurrentHashMap<String, Entry>()
    private val infos = ConcurrentHashMap<String, Info>()
    private val server = ServerSocket(0, 16, bindAddress)
    private val random = SecureRandom()
    private val youtube by lazy { YouTubeDataSource.Factory(app) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    init {
        thread(name = "cast-file-server", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                thread(name = "cast-file-request", isDaemon = true) { socket.use(::serve) }
            }
        }
    }

    /** A file on this phone. */
    fun publish(uri: Uri): String = add(Entry.File(uri))

    /**
     * A YouTube Music track, proxied through the phone. Opens it once to learn its length and type,
     * so call off the main thread. Returns the address and the content type for the receiver.
     */
    fun publishYouTube(uri: Uri, cacheKey: String?): Pair<String, String> {
        keepAwake()
        val entry = Entry.YouTube(uri, cacheKey)
        val token = token()
        val info = probe(entry)
        files[token] = entry
        infos[token] = info
        return address(token) to info.type
    }

    /**
     * An add-on's file, relayed through the phone. The receiver seeks a stream (and starts one mid-way)
     * with byte ranges; an add-on host that ignores them made it play from the start while reporting
     * the asked position. Relayed, every range is answered properly, from the host's ranges or by
     * skipping to the asked byte.
     */
    fun publishRemote(url: String, type: String): String {
        keepAwake()
        return add(Entry.Remote(url, type))
    }

    private fun add(entry: Entry): String = token().also { files[it] = entry }.let(::address)
    private fun token(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    private fun address(token: String) = "http://${bindAddress.hostAddress}:${server.localPort}/$token"

    /** A speaker group is played by its leader, which need not be the device the session names. */
    private fun allowed(peer: InetAddress): Boolean =
        peer == allowedPeer || (peer is Inet4Address && (peer.isSiteLocalAddress || peer.isLinkLocalAddress))

    private fun serve(socket: Socket) {
        if (!allowed(socket.inetAddress)) return
        val input = socket.getInputStream().bufferedReader()
        val request = input.readLine()?.split(' ') ?: return
        var rangeStart = 0L
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) {
                rangeStart = line.substringAfter("bytes=", "0").substringBefore('-').trim().toLongOrNull() ?: 0L
            }
        }
        val output = socket.getOutputStream()
        val token = request.getOrNull(1)?.trimStart('/').orEmpty()
        val entry = files[token]
        if (entry == null || request.firstOrNull() !in setOf("GET", "HEAD")) { respond(output, "404 Not Found", "Content-Length: 0\r\n"); return }
        when (entry) {
            is Entry.File -> serveFile(output, entry.uri, rangeStart, head = request.first() == "HEAD")
            is Entry.YouTube -> serveYouTube(output, token, entry, rangeStart, head = request.first() == "HEAD")
            is Entry.Remote -> serveRemote(output, entry, rangeStart, head = request.first() == "HEAD")
        }
    }

    private fun serveFile(output: OutputStream, uri: Uri, rangeStart: Long, head: Boolean) {
        val resolver = app.contentResolver
        val length = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        val type = resolver.getType(uri) ?: "application/octet-stream"
        if (length < 0 || rangeStart >= length && length > 0) { respond(output, "416 Range Not Satisfiable", "Content-Length: 0\r\n"); return }
        respond(output, status(rangeStart), headers(type, length, rangeStart))
        if (head) return
        resolver.openInputStream(uri)?.use { raw ->
            BufferedInputStream(raw).use { stream ->
                var skipped = 0L
                while (skipped < rangeStart) {
                    val step = stream.skip(rangeStart - skipped)
                    if (step <= 0) return
                    skipped += step
                }
                try { stream.copyTo(output) } catch (_: IOException) { /* The receiver seeked or left. */ }
            }
        }
    }

    private fun serveYouTube(output: OutputStream, token: String, entry: Entry.YouTube, rangeStart: Long, head: Boolean) {
        val info = infos[token] ?: runCatching { probe(entry) }.getOrNull()?.also { infos[token] = it }
        if (info == null) { respond(output, "502 Bad Gateway", "Content-Length: 0\r\n"); return }
        if (info.length > 0 && rangeStart >= info.length) { respond(output, "416 Range Not Satisfiable", "Content-Length: 0\r\n"); return }
        // A length the CDN did not state leaves nothing to answer a range with: the whole file, from its start.
        val start = if (info.length > 0) rangeStart else 0L
        if (head) { respond(output, status(start), headers(info.type, info.length, start)); return }
        val source = youtube.createDataSource()
        try {
            source.open(spec(entry, start))
        } catch (e: IOException) {
            runCatching { source.close() }
            respond(output, "502 Bad Gateway", "Content-Length: 0\r\n")
            return
        }
        try {
            respond(output, status(start), headers(info.type, info.length, start))
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = source.read(buffer, 0, buffer.size)
                if (read == C.RESULT_END_OF_INPUT) break
                output.write(buffer, 0, read)
            }
            output.flush()
        } catch (_: IOException) {
            // The receiver seeked or left.
        } finally {
            runCatching { source.close() }
        }
    }

    private fun serveRemote(output: OutputStream, entry: Entry.Remote, rangeStart: Long, head: Boolean) {
        val request = okhttp3.Request.Builder().url(entry.url)
            .apply { if (rangeStart > 0) header("Range", "bytes=$rangeStart-") }
            .build()
        val response = try {
            `in`.melo.data.addons.AddonClient.client.newCall(request).execute()
        } catch (e: IOException) {
            respond(output, "502 Bad Gateway", "Content-Length: 0\r\n")
            return
        }
        response.use {
            val body = response.body
            if (!response.isSuccessful || body == null) { respond(output, "502 Bad Gateway", "Content-Length: 0\r\n"); return }
            val bodyLength = body.contentLength()
            // The whole file's length: from the host's Content-Range when it answered the range, else the body.
            val total = if (response.code == 206) {
                response.header("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull() ?: -1L
            } else bodyLength
            val skip = if (response.code == 206) 0L else rangeStart
            // A host that ignored the range, with no length to answer one with: the whole file.
            val start = if (total > 0) rangeStart else 0L
            if (total > 0 && start >= total) { respond(output, "416 Range Not Satisfiable", "Content-Length: 0\r\n"); return }
            respond(output, status(start), headers(entry.type, total, start))
            if (head) return
            try {
                body.byteStream().use { stream ->
                    if (skip > 0 && start > 0) {
                        var skipped = 0L
                        while (skipped < skip) {
                            val step = stream.skip(skip - skipped)
                            if (step <= 0) return
                            skipped += step
                        }
                    }
                    stream.copyTo(output, 64 * 1024)
                }
            } catch (_: IOException) {
                // The receiver seeked or left.
            }
        }
    }

    /** Opens the track from its start to read its length and what kind of file it is. */
    private fun probe(entry: Entry.YouTube): Info {
        val source: DataSource = youtube.createDataSource()
        try {
            val length = source.open(spec(entry, 0))
            val head = ByteArray(12)
            var filled = 0
            while (filled < head.size) {
                val read = source.read(head, filled, head.size - filled)
                if (read == C.RESULT_END_OF_INPUT) break
                filled += read
            }
            return Info(if (length == C.LENGTH_UNSET.toLong()) -1L else length, sniff(head, filled))
        } finally {
            runCatching { source.close() }
        }
    }

    private fun spec(entry: Entry.YouTube, position: Long): DataSpec = DataSpec.Builder()
        .setUri(entry.uri).setPosition(position)
        .apply { entry.cacheKey?.let(::setKey) }
        .build()

    private fun status(rangeStart: Long) = if (rangeStart > 0) "206 Partial Content" else "200 OK"

    private fun headers(type: String, length: Long, rangeStart: Long): String = buildString {
        append("Content-Type: $type\r\nAccept-Ranges: bytes\r\n")
        if (length > 0) {
            append("Content-Length: ${length - rangeStart}\r\n")
            if (rangeStart > 0) append("Content-Range: bytes $rangeStart-${length - 1}/$length\r\n")
        }
    }

    private fun respond(output: OutputStream, status: String, headers: String) {
        output.write("HTTP/1.1 $status\r\n${headers}Connection: close\r\n\r\n".toByteArray())
        output.flush()
    }

    /** The phone serves the audio while the receiver plays it, screen off or not. */
    @Suppress("DEPRECATION")
    @Synchronized private fun keepAwake() {
        if (wakeLock == null) {
            wakeLock = app.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "melo:cast-server")
                ?.apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        }
        if (wifiLock == null) {
            wifiLock = app.getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "melo:cast-server")
                ?.apply { setReferenceCounted(false); acquire() }
        }
    }

    @Synchronized override fun close() {
        files.clear()
        infos.clear()
        server.close()
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    private companion object {
        /** What the first bytes of a stream say it is; the receiver picks its decoder from this. */
        fun sniff(head: ByteArray, length: Int): String {
            fun at(i: Int) = if (i < length) head[i].toInt() and 0xFF else -1
            return when {
                at(0) == 0x1A && at(1) == 0x45 && at(2) == 0xDF && at(3) == 0xA3 -> "audio/webm"
                at(4) == 'f'.code && at(5) == 't'.code && at(6) == 'y'.code && at(7) == 'p'.code -> "audio/mp4"
                at(0) == 'f'.code && at(1) == 'L'.code && at(2) == 'a'.code && at(3) == 'C'.code -> "audio/flac"
                at(0) == 'O'.code && at(1) == 'g'.code && at(2) == 'g'.code && at(3) == 'S'.code -> "audio/ogg"
                at(0) == 'I'.code && at(1) == 'D'.code && at(2) == '3'.code -> "audio/mpeg"
                at(0) == 0xFF && (at(1) and 0xE0) == 0xE0 -> "audio/mpeg"
                else -> "audio/mp4"
            }
        }
    }
}
