/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.viewmodel

import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.mediarouter.media.MediaRouterParams
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import `in`.melo.R
import `in`.melo.MeloModel
import `in`.melo.data.Music
import `in`.melo.data.isLocalTrack
import `in`.melo.data.NetworkMonitor
import `in`.melo.data.addons.AddonResolver
import `in`.melo.data.addons.AddonStream
import `in`.melo.data.addons.AddonUris
import `in`.melo.data.addons.StreamTransport
import `in`.melo.playback.AddonPlayback
import `in`.melo.playback.LocalCastServer
import `in`.melo.playback.LosslessUpgrade
import `in`.melo.playback.Playback
import `in`.melo.playback.YouTubeUris
import `in`.melo.playback.addonTargetOf
import `in`.melo.playback.playableItem
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import org.json.JSONObject

/** What the Cast device reports while it plays the queue; [mediaId] is the queue track it is on. */
data class RemotePlayback(
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val mediaId: String?,
    /** The track itself, for a screen whose queue is not restored yet. */
    val track: Music? = null,
)

/**
 * Output devices for the cast panel. Bluetooth and system routes carry every track.
 *
 * Google Cast plays the same audio the phone would: an add-on's copy when one holds the track (the
 * receiver is handed its URL and fetches it itself), otherwise YouTube Music, which the phone reads
 * and serves to the receiver over the local network, and device files, served the same way.
 *
 * The phone's player stays the owner of the queue and is held paused; the receiver owns the clock.
 * The phone moving to another track loads it on the receiver; the receiver finishing a track moves
 * the phone to the next one. The receiver holds the playing track and a couple after it, so it moves
 * on with no gap.
 *
 * One controller serves the whole process ([forModel]): a cast session outlives Melo's screen,
 * which Android recreates freely (unlocking the phone, opening it from the notification). A new
 * screen attaches to the running controller instead of starting over; while no screen is attached,
 * the controller keeps queueing from the last queue it saw.
 */
class CastController private constructor(
    private var model: MeloModel,
    private var toast: (String) -> Unit,
) {
    private val context: Context = model.getApplication<android.app.Application>().applicationContext
    private val router: MediaRouter by lazy {
        MediaRouter.getInstance(context).also {
            it.routerParams = MediaRouterParams.Builder().setMediaTransferReceiverEnabled(true).build()
        }
    }
    private val selector by lazy {
        MediaRouteSelector.Builder()
            .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID))
            .addControlCategory(MediaControlIntent.CATEGORY_LIVE_AUDIO)
            .addControlCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK)
            .build()
    }
    private val mutableRoutes = MutableStateFlow<List<MediaRouter.RouteInfo>>(emptyList())
    val castRoutes: StateFlow<List<MediaRouter.RouteInfo>> = mutableRoutes.asStateFlow()
    private val mutableSelected = MutableStateFlow<MediaRouter.RouteInfo?>(null)
    val selectedRoute: StateFlow<MediaRouter.RouteInfo?> = mutableSelected.asStateFlow()
    private val mutableRefreshing = MutableStateFlow(false)
    val isRefreshingRoutes: StateFlow<Boolean> = mutableRefreshing.asStateFlow()
    private val mutableConnecting = MutableStateFlow(false)
    val isCastConnecting: StateFlow<Boolean> = mutableConnecting.asStateFlow()
    private val mutableRemoteActive = MutableStateFlow(false)
    val isRemotePlaybackActive: StateFlow<Boolean> = mutableRemoteActive.asStateFlow()
    private val mutableRemote = MutableStateFlow<RemotePlayback?>(null)
    val remotePlayback: StateFlow<RemotePlayback?> = mutableRemote.asStateFlow()
    private val mutableRouteVolume = MutableStateFlow(0)
    val routeVolume: StateFlow<Int> = mutableRouteVolume.asStateFlow()
    private val mutableWifiConnected = MutableStateFlow(false)
    val isWifiEnabled: StateFlow<Boolean> = mutableWifiConnected.asStateFlow()
    private val mutableWifiRadio = MutableStateFlow(false)
    val isWifiRadioOn: StateFlow<Boolean> = mutableWifiRadio.asStateFlow()
    private val mutableWifiName = MutableStateFlow<String?>(null)
    val wifiName: StateFlow<String?> = mutableWifiName.asStateFlow()
    private val mutableBluetoothOn = MutableStateFlow(false)
    val isBluetoothEnabled: StateFlow<Boolean> = mutableBluetoothOn.asStateFlow()
    private val mutableBluetoothName = MutableStateFlow<String?>(null)
    val bluetoothName: StateFlow<String?> = mutableBluetoothName.asStateFlow()
    private val mutableBluetoothDevices = MutableStateFlow<List<BluetoothAudioDeviceState>>(emptyList())
    val bluetoothAudioDeviceStates: StateFlow<List<BluetoothAudioDeviceState>> = mutableBluetoothDevices.asStateFlow()

    private var server: LocalCastServer? = null
    private var session: CastSession? = null
    private var castContext: CastContext? = null

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes()
        override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = publishRoutes()
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = publishRoutes()
        override fun onRouteUnselected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = publishRoutes()
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(castSession: CastSession) { mutableConnecting.value = true }
        override fun onSessionStarted(castSession: CastSession, sessionId: String) = begin(castSession)
        override fun onSessionStartFailed(castSession: CastSession, error: Int) { mutableConnecting.value = false }
        override fun onSessionResuming(castSession: CastSession, sessionId: String) { mutableConnecting.value = true }
        override fun onSessionResumed(castSession: CastSession, wasSuspended: Boolean) = begin(castSession)
        override fun onSessionResumeFailed(castSession: CastSession, error: Int) { mutableConnecting.value = false }
        override fun onSessionSuspended(castSession: CastSession, reason: Int) = Unit
        override fun onSessionEnding(castSession: CastSession) = end()
        override fun onSessionEnded(castSession: CastSession, error: Int) = end()
    }

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() = onStatus()
        override fun onQueueStatusUpdated() = onStatus()
    }
    private val progress = RemoteMediaClient.ProgressListener { _, _ -> publishRemote() }

    private fun ensureCastContext(): CastContext? = castContext ?: runCatching {
        CastContext.getSharedInstance(context).also {
            it.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
            castContext = it
        }
    }.getOrNull()

    fun refreshCastRoutes() {
        ensureCastContext()
        mutableRefreshing.value = true
        router.addCallback(selector, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN or MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
        publishRoutes()
        refreshConnectivity()
        mutableRefreshing.value = false
    }

    fun stopDiscovery() = router.removeCallback(routerCallback)

    private fun publishRoutes() {
        mutableRoutes.value = router.routes.filter { it.matchesSelector(selector) && it.isEnabled }
        val selected = router.selectedRoute
        mutableSelected.value = selected
        mutableRouteVolume.value = selected.volume
        mutableBluetoothName.value = selected.takeIf { it.deviceType == MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH_A2DP }?.name
    }

    @Suppress("DEPRECATION", "MissingPermission")
    fun refreshConnectivity() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        mutableWifiConnected.value = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        mutableWifiRadio.value = context.applicationContext.getSystemService(WifiManager::class.java).isWifiEnabled
        mutableWifiName.value = null
        mutableBluetoothOn.value = runCatching { context.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
    }

    fun selectRoute(route: MediaRouter.RouteInfo) { route.select(); publishRoutes() }
    fun disconnect() { router.unselect(MediaRouter.UNSELECT_REASON_STOPPED); publishRoutes() }
    fun setRouteVolume(volume: Int) {
        router.selectedRoute.requestSetVolume(volume)
        mutableRouteVolume.value = volume
    }

    private val client: RemoteMediaClient? get() = session?.remoteMediaClient
    /** The process's, not a screen's: the session goes on while Melo's screen is recreated. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /** The last queue a screen showed, for queueing while none is attached. */
    private var lastQueue: List<Music> = emptyList()
    /** Every track sent to the receiver, by media id, for its title on a screen not caught up yet. */
    private val known = HashMap<String, Music>()
    private var follow: Job? = null
    /** The track the receiver was last asked to play, or moved to by itself. */
    private var targetId: String? = null
    /** Raised for every load, so a slow lookup for an old track is dropped. */
    private var generation = 0
    private var loading = false
    private var toppingUp = false
    /** Tracks whose add-on copy the receiver could not play: they are sent from YouTube Music instead. */
    private val youTubeOnly = HashSet<String>()
    /**
     * The receiver's queue as this phone built it, in order. Kept here because the queue items in
     * the receiver's status are not always filled in, which left nothing queued after the first track.
     */
    private val sent = mutableListOf<String>()
    /** Where the last load asked the receiver to start, for a retry of the same track. */
    private var loadPositionMs = 0L
    private var lastLogged = ""

    /**
     * Raised while a screen's queue does not hold the receiver's track yet: a screen just attached,
     * or a session picked up after Melo restarted. The receiver's track is kept until the queue,
     * restored a moment later, holds it; [reloadOnAdopt] says whether it must then be sent again
     * (after a restart the addresses an earlier server gave it are gone).
     */
    private var adopting = false
    private var reloadOnAdopt = false

    init {
        // Melo restarted while a session ran: pick it up where it is.
        ensureCastContext()?.sessionManager?.currentCastSession?.takeIf { it.isConnected }?.let(::begin)
    }

    /** A new screen takes over: its player is followed from now on. */
    private fun attach(model: MeloModel, toast: (String) -> Unit) {
        this.model = model
        this.toast = toast
        if (!mutableRemoteActive.value) return
        follow?.cancel()
        if (targetId != null) { adopting = true; reloadOnAdopt = false }
        follow = scope.launch { model.player.state.collect { onLocal(it) } }
    }

    /** [model]'s screen is gone. The session, the server and the receiver's queue carry on. */
    fun detach(model: MeloModel) {
        if (this.model !== model) return
        follow?.cancel(); follow = null
        toast = {}
    }

    private val attached: Boolean get() = follow != null && !adopting

    /** The phone's queue, or the last one seen while no screen can say. */
    private fun phoneQueue(): List<Music> =
        if (attached) model.player.state.value.queue.also { lastQueue = it } else lastQueue

    /** Moves the phone's player to [id], when a screen is there to move. */
    private fun followOnPhone(id: String) {
        if (!attached) return
        val index = model.player.state.value.queue.indexOfFirst { it.id == id }
        if (index >= 0) model.player.moveTo(index)
    }

    private fun begin(castSession: CastSession) {
        if (session === castSession && mutableRemoteActive.value) return
        session = castSession
        mutableConnecting.value = false
        val device = castSession.castDevice ?: return
        val address = localAddress()
        if (address == null) { toast(context.getString(R.string.cast_no_network)); return }
        server?.close()
        server = runCatching { LocalCastServer(context, device.inetAddress, address) }.getOrNull() ?: return
        val remote = castSession.remoteMediaClient ?: return
        remote.registerCallback(mediaCallback)
        remote.addProgressListener(progress, 1000L)
        youTubeOnly.clear()
        mutableRemoteActive.value = true
        val state = model.player.state.value
        model.player.pause()
        // A receiver already playing one of Melo's tracks is picked up where it is; the track is loaded
        // again, since the addresses an earlier server gave it are gone. The phone's queue may not be
        // restored yet: then the receiver's track is kept until it is (see onLocal).
        val playingId = remoteMediaId()
        val playingThere = playingId?.let { id -> state.queue.firstOrNull { it.id == id } }
        when {
            playingThere != null -> {
                state.queue.indexOf(playingThere).takeIf { it >= 0 }?.let(model.player::moveTo)
                load(playingThere, remote.approximateStreamPosition)
            }
            playingId != null && remote.mediaStatus?.playerState != MediaStatus.PLAYER_STATE_IDLE -> {
                targetId = playingId
                adopting = true
                reloadOnAdopt = true
            }
            else -> state.track?.let { load(it, state.positionMs.toLong()) }
        }
        follow?.cancel()
        follow = scope.launch { model.player.state.collect { onLocal(it) } }
    }

    private fun end() {
        follow?.cancel(); follow = null
        val last = mutableRemote.value
        session?.remoteMediaClient?.run {
            removeProgressListener(progress)
            unregisterCallback(mediaCallback)
        }
        session = null
        server?.close(); server = null
        mutableConnecting.value = false
        generation++
        loading = false
        targetId = null
        adopting = false
        reloadOnAdopt = false
        sent.clear()
        if (mutableRemoteActive.value) {
            mutableRemoteActive.value = false
            mutableRemote.value = null
            // Playback comes back to the phone where the receiver stopped, paused.
            if (last != null) {
                val queue = model.player.state.value.queue
                val index = queue.indexOfFirst { it.id == last.mediaId }
                if (index >= 0) {
                    model.player.moveTo(index)
                    model.player.seek(last.positionMs.toInt())
                }
            }
        }
    }

    /** The phone's player changed: a skip, a tap on another track, a new list. */
    private fun onLocal(state: Playback) {
        if (!mutableRemoteActive.value) return
        // Whatever the phone was asked to play goes to the receiver; the phone stays quiet.
        val started = state.playing
        if (started) model.player.pause()
        if (adopting) {
            val index = state.queue.indexOfFirst { it.id == targetId }
            when {
                index >= 0 -> {
                    adopting = false
                    lastQueue = state.queue
                    model.player.moveTo(index)
                    if (reloadOnAdopt) load(state.queue[index], client?.approximateStreamPosition ?: 0L) else topUp()
                    reloadOnAdopt = false
                    return
                }
                // Something else was asked for on the phone: that wins.
                started -> { adopting = false; reloadOnAdopt = false }
                else -> return
            }
        }
        lastQueue = state.queue
        val track = state.track ?: return
        when {
            track.id != targetId -> load(track, 0L)
            // Play pressed on the phone (its notification, a headset) for the track the receiver holds.
            started && client?.isPlaying == false && !loading -> client?.play()
            else -> topUp()
        }
    }

    /** Plays [track] on the receiver from [positionMs], then queues the tracks after it. */
    private fun load(track: Music, positionMs: Long) {
        val remote = client ?: return
        val asked = ++generation
        targetId = track.id
        loadPositionMs = positionMs
        loading = true
        Log.i(TAG, "load ${track.id} at ${positionMs}ms")
        scope.launch {
            val item = queueItem(track, autoplay = true)
            if (asked != generation) return@launch
            loading = false
            if (item == null) {
                toast(context.getString(R.string.cast_track_failed))
                return@launch
            }
            sent.clear()
            sent.add(track.id)
            known[track.id] = track
            remote.queueLoad(arrayOf(item), 0, MediaStatus.REPEAT_MODE_REPEAT_OFF, positionMs, null)
                .setResultCallback { if (asked == generation) topUp() }
        }
    }

    /** Keeps [AHEAD] tracks queued after the receiver's current one, read from the phone's queue. */
    private fun topUp() {
        if (loading || toppingUp || sent.isEmpty()) return
        val remote = client ?: return
        val playing = remoteMediaId() ?: targetId ?: return
        val at = sent.indexOf(playing)
        if (at < 0) return
        val missing = AHEAD - (sent.size - 1 - at)
        if (missing <= 0) return
        val next = tracksAfter(sent.last(), missing)
        if (next.isEmpty()) return
        val asked = generation
        toppingUp = true
        scope.launch {
            val built = next.mapNotNull { track -> queueItem(track, autoplay = true)?.let { track.id to it } }
            toppingUp = false
            if (asked != generation || built.isEmpty() || client !== remote) return@launch
            sent.addAll(built.map { it.first })
            next.forEach { known[it.id] = it }
            remote.queueInsertItems(built.map { it.second }.toTypedArray(), MediaQueueItem.INVALID_ITEM_ID, null)
                .setResultCallback { result ->
                    if (!result.status.isSuccess && asked == generation) {
                        Log.w(TAG, "receiver refused queued tracks: ${result.status}")
                        sent.removeAll(built.map { it.first }.toSet())
                    }
                }
        }
    }

    /** Up to [count] tracks of the phone's queue after [id], skipping any already sent. */
    private fun tracksAfter(id: String, count: Int): List<Music> {
        val queue = phoneQueue()
        val from = queue.indexOfFirst { it.id == id }
        if (from < 0) return emptyList()
        return queue.drop(from + 1).filter { it.id !in sent }.take(count)
    }

    private fun onStatus() {
        publishRemote()
        val remote = client ?: return
        val status = remote.mediaStatus ?: return
        val playingId = remoteMediaId()
        val line = "state=${status.playerState} idle=${status.idleReason} item=$playingId target=$targetId sent=$sent " +
            "seekable=${status.isMediaCommandSupported(MediaStatus.COMMAND_SEEK)}"
        if (line != lastLogged) {
            lastLogged = line
            Log.i(TAG, "$line at ${remote.approximateStreamPosition}ms of ${remote.streamDuration}ms")
        }
        // The receiver could not play an add-on copy (a sample rate it cannot decode, say): YouTube Music then.
        if (status.playerState == MediaStatus.PLAYER_STATE_IDLE && status.idleReason == MediaStatus.IDLE_REASON_ERROR) {
            val failed = status.mediaInfo?.customData?.optString(KEY_MEDIA_ID)?.ifEmpty { null } ?: targetId
            val track = known[failed] ?: phoneQueue().firstOrNull { it.id == failed }
            if (track != null && youTubeOnly.add(track.id)) {
                // It failed as it started: retry where it was asked to start, not from the top.
                val at = if (track.id == targetId) loadPositionMs else 0L
                Log.w(TAG, "receiver could not play ${track.id}; sending YouTube Music's copy at ${at}ms")
                load(track, at)
            }
            return
        }
        // The receiver ran out of queued tracks (one could not be prepared in time): carry on from the phone's queue.
        if (status.playerState == MediaStatus.PLAYER_STATE_IDLE && status.idleReason == MediaStatus.IDLE_REASON_FINISHED) {
            if (loading) return
            val finished = playingId ?: targetId ?: return
            if (sent.lastOrNull() == finished) {
                tracksAfter(finished, 1).firstOrNull()?.let { next ->
                    load(next, 0L)
                    followOnPhone(next.id)
                }
            }
            return
        }
        if (loading || playingId == null || playingId == targetId) return
        // The receiver moved on by itself: the phone follows, quietly.
        targetId = playingId
        followOnPhone(playingId)
        topUp()
    }

    /** The receiver's entry for [track], or null when there is nothing it can play. */
    private suspend fun queueItem(track: Music, autoplay: Boolean): MediaQueueItem? {
        val files = server ?: return null
        val (url, type) = withContext(Dispatchers.IO) {
            runCatching { withTimeoutOrNull(RESOLVE_BUDGET_MS) { streamFor(files, track) } }
                .onFailure { Log.w(TAG, "could not resolve ${track.id} for casting", it) }
                .getOrNull()
        } ?: return null
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            putString(MediaMetadata.KEY_TITLE, track.title)
            putString(MediaMetadata.KEY_ARTIST, track.subtitle)
            track.album.takeIf { it.isNotBlank() }?.let { putString(MediaMetadata.KEY_ALBUM_TITLE, it) }
            `in`.melo.data.largestSpotifyImage(track.imageUrl)?.takeIf { it.startsWith("http") }
                ?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(type)
            .setMetadata(metadata)
            .setCustomData(JSONObject().put(KEY_MEDIA_ID, track.id))
            .apply { if (track.durationMs > 0) setStreamDuration(track.durationMs.toLong()) }
            .build()
        return MediaQueueItem.Builder(info).setAutoplay(autoplay).build()
    }

    /**
     * Where the receiver reads [track] from, and what it is: the same choice the phone's player
     * makes, so an add-on ranked above YouTube Music is what the room hears.
     */
    private suspend fun streamFor(files: LocalCastServer, track: Music): Pair<String, String>? {
        if (track.isLocalTrack) {
            val uri = Uri.parse(track.mediaUri ?: return null)
            return files.publish(uri) to (context.contentResolver.getType(uri) ?: "audio/mpeg")
        }
        val item = playableItem(context, track)
        val uri = item.localConfiguration?.uri ?: return null
        AddonUris.parse(uri)?.let { (addonId, trackId) ->
            return AddonResolver.streamRow(addonId, trackId)?.stream?.let { direct(files, it) }
                ?.also { Log.i(TAG, "${track.id}: add-on row $addonId (${it.second})") }
        }
        if (YouTubeUris.isYouTube(uri)) {
            if (track.id !in youTubeOnly) {
                // The add-on copy the phone's player already found: no second lookup, which an add-on
                // may rate-limit or, with its host unreachable, wait out for nothing.
                (LosslessUpgrade.streamFor(item.mediaId) ?: AddonPlayback.served[item.mediaId])
                    ?.let { found -> direct(files, found.stream)?.also { Log.i(TAG, "${track.id}: ${found.addonName} as the phone found it (${it.second})") } }
                    ?.let { return it }
            }
            if (track.id !in youTubeOnly && NetworkMonitor.online.value && AddonResolver.directStreamActive()) {
                withTimeoutOrNull(ADDON_BUDGET_MS) { AddonResolver.directStream(item.mediaId, addonTargetOf(item), lossyFallback = true) }
                    ?.let { found -> direct(files, found.stream)?.also { Log.i(TAG, "${track.id}: ${found.addonName} ${found.format.summary} (${it.second})") } }
                    ?.let { return it }
            }
            // YouTube Music's copy is read by the phone, which knows how to ask the CDN for it.
            return files.publishYouTube(uri, item.localConfiguration?.customCacheKey)
                .also { Log.i(TAG, "${track.id}: YouTube Music via the phone (${it.second})") }
        }
        // A podcast episode or an audiobook chapter: a plain address the receiver can open.
        return uri.toString().takeIf { uri.scheme == "http" || uri.scheme == "https" }?.let { it to "audio/mpeg" }
    }

    /** An add-on's answer, handed to the receiver as is. */
    private fun direct(files: LocalCastServer, stream: AddonStream): Pair<String, String>? {
        if (stream.url.isBlank()) return null
        val type = when (stream.transport) {
            StreamTransport.Dash -> "application/dash+xml"
            StreamTransport.Hls -> "application/x-mpegurl"
            StreamTransport.File -> return files.publishRemote(stream.url, fileType(stream)) to fileType(stream)
        }
        return stream.url to type
    }

    private fun fileType(stream: AddonStream): String {
        stream.mimeType?.lowercase()?.takeIf { it.startsWith("audio/") }?.let { return it }
        val container = stream.statedContainer.orEmpty()
        val codec = stream.statedCodec.orEmpty()
        val extension = stream.url.substringBefore('?').substringAfterLast('.', "").lowercase()
        val hint = "$container $extension"
        return when {
            "mp4" in hint || "m4a" in hint -> "audio/mp4"
            "flac" in hint || "flac" in codec -> "audio/flac"
            "webm" in hint -> "audio/webm"
            "ogg" in hint || "opus" in hint || "opus" in codec || "vorbis" in codec -> "audio/ogg"
            "mp3" in hint || "mp3" in codec -> "audio/mpeg"
            "wav" in hint -> "audio/wav"
            "aac" in codec || "alac" in codec -> "audio/mp4"
            else -> "audio/flac"
        }
    }

    private fun MediaQueueItem.mediaId(): String? = media?.customData?.optString(KEY_MEDIA_ID)?.ifEmpty { null }

    private fun remoteMediaId(): String? {
        val status = client?.mediaStatus ?: return null
        return status.getQueueItemById(status.currentItemId)?.mediaId()
            ?: status.mediaInfo?.customData?.optString(KEY_MEDIA_ID)?.ifEmpty { null }
    }

    private fun publishRemote() {
        val remote = client ?: return
        remote.mediaStatus ?: return
        val id = remoteMediaId() ?: targetId
        mutableRemote.value = RemotePlayback(remote.isPlaying, remote.approximateStreamPosition, remote.streamDuration, id, id?.let(known::get))
    }

    fun togglePlayback() { client?.togglePlayback() }
    /** Skips move the phone's queue, which then loads the receiver: radio and autoplay keep working. */
    fun next() { model.player.next() }
    fun previous() {
        val position = client?.approximateStreamPosition ?: 0L
        if (position > RESTART_THRESHOLD_MS) { seek(0); return }
        val state = model.player.state.value
        val index = state.queue.indexOfFirst { it.id == targetId }.takeIf { it >= 0 } ?: state.index
        if (index > 0) model.player.moveTo(index - 1) else seek(0)
    }
    fun seek(positionMs: Long) { client?.seek(MediaSeekOptions.Builder().setPosition(positionMs).build()) }

    private fun localAddress(): java.net.InetAddress? = NetworkInterface.getNetworkInterfaces()?.toList()
        ?.filter { it.isUp && !it.isLoopback && it.name.startsWith("wlan") }
        ?.flatMap { it.inetAddresses.toList() }
        ?.firstOrNull { it is Inet4Address }

    companion object {
        private var shared: CastController? = null

        /** The process's controller, now following [model]'s player. Main thread only. */
        fun forModel(model: MeloModel, toast: (String) -> Unit): CastController =
            shared?.also { it.attach(model, toast) } ?: CastController(model, toast).also { shared = it }

        private const val TAG = "MeloCast"
        private const val KEY_MEDIA_ID = "meloMediaId"
        /** Past this an add-on lookup gives way to YouTube Music, so a host that cannot be reached costs little. */
        private const val ADDON_BUDGET_MS = 8_000L
        /** Tracks the receiver keeps queued after the one it plays. */
        private const val AHEAD = 2
        /** Past this, an add-on is treated as not holding the track, as on the phone. */
        private const val RESOLVE_BUDGET_MS = 20_000L
        private const val RESTART_THRESHOLD_MS = 3_000L
    }
}
