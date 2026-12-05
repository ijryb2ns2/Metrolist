package com.metrolist.shared.playback

import androidx.compose.runtime.snapshotFlow
import com.metrolist.innertubex.bodyAsJsonObjectLimited
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.shared.api.YouTubeRepository
import com.metrolist.shared.api.musicvideo.CounterpartPositionMap
import com.metrolist.shared.api.musicvideo.MusicVideoResolver
import com.metrolist.shared.api.musicvideo.MusicVideoResult
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.Event
import com.metrolist.shared.db.entities.RelatedSongMap
import com.metrolist.shared.db.upsertHistorySong
import com.metrolist.shared.db.withDatabaseTransaction
import com.metrolist.shared.deviceconnect.DcLocalPlaybackState
import com.metrolist.shared.deviceconnect.DcPlaybackAction
import com.metrolist.shared.deviceconnect.DcPlaybackCommand
import com.metrolist.shared.deviceconnect.DcPlaybackSnapshot
import com.metrolist.shared.deviceconnect.DcRepeatMode
import com.metrolist.shared.deviceconnect.DcScrobbleSession
import com.metrolist.shared.deviceconnect.DeviceConnectPlaybackPort
import com.metrolist.shared.deviceconnect.DeviceConnectRemote
import com.metrolist.shared.deviceconnect.forDeviceConnect
import com.metrolist.shared.deviceconnect.sameDcQueue
import com.metrolist.shared.listentogether.ListenTogetherManager
import com.metrolist.shared.listentogether.listenTogetherControls
import com.metrolist.shared.model.MUSIC_VIDEO_TYPE_OMV
import com.metrolist.shared.model.RadioQueueChip
import com.metrolist.shared.model.RadioQueuePage
import com.metrolist.shared.model.RadioRecommendationHistory
import com.metrolist.shared.model.RepeatMode
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.buildRadioQueueRecommendations
import com.metrolist.shared.model.canSwitchToMusicVideo
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isNonMusicalVideo
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.model.selectRadioQueueChip
import com.metrolist.shared.playback.QUEUE_SOURCE_AUTO_MIX
import com.metrolist.shared.scrobble.ScrobbleManager
import com.metrolist.shared.settings.ResumeOnOpenMode
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.PodcastLibrary
import com.metrolist.shared.state.PodcastPlaybackProgress
import com.metrolist.shared.storage.IosAudioDownloadManager
import com.metrolist.shared.ui.playback.PlaybackController
import com.metrolist.shared.ui.playback.PlaybackError
import com.metrolist.shared.ui.playback.PlaybackUiState
import com.metrolist.shared.ui.playback.isQualifiedLocalPlay
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.utils.normalizePlaybackTempo
import com.metrolist.shared.youtube.extraction.models.toContentHints
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.StreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.concurrent.Volatile
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillTerminateNotification
import platform.UIKit.UIBackgroundTaskIdentifier
import platform.UIKit.UIBackgroundTaskInvalid
import platform.UIKit.UIDevice
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val RELATED_SONGS_LIMIT = 20
private const val SUGGESTION_PREPARE_LEAD_MS = 10_000L

private class PromotedSuggestion(
    val playbackInstanceId: Long,
    val queueIdentity: Any?,
    val entryKey: Long,
    val song: SongItem,
) {
    var restoreToSuggestions: Boolean = true
}

// AVFoundation plays Opus-in-MP4 only from iOS 17; iOS 16 decodes the remuxed asset as silence.
private val iosOpusRemuxSupported: Boolean =
    (
        UIDevice.currentDevice.systemVersion
            .substringBefore('.')
            .toIntOrNull() ?: 0
    ) >= 17

private const val MUSIC_VIDEO_PREWARM_TTL_MS = 25L * 60L * 1000L

internal class IosPlaybackController(
    private val player: MusicPlayer,
    private val resolver: StreamResolver,
    private val database: MusicDatabase,
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val audioStorage: IosAudioDownloadManager? = null,
    private val persistenceDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val musicVideoResolver: MusicVideoResolver = MusicVideoResolver(),
    private val videoSongLookup: (suspend (String) -> SongItem?)? = null,
    private val videoPlaybackDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val repository: () -> YouTubeRepository = { GlobalYouTubeRepository.instance },
) : PlaybackController {
    override val supportsVideoPlayback = true
    override val supportsCasting = false
    override val autoMixPreviewProgress: StateFlow<Float?> get() = player.autoMixPreviewProgress
    private val _autoMixPreviewLoading = MutableStateFlow(false)
    override val autoMixPreviewLoading: StateFlow<Boolean> get() = _autoMixPreviewLoading
    private val _videoModeError = MutableStateFlow<String?>(null)
    override val videoModeError: StateFlow<String?> get() = _videoModeError
    private var autoMixPreviewJob: Job? = null

    private fun transitionLeadMs(): Long {
        val crossfadeMs = if (Settings.shared.crossfadeEnabled) (Settings.shared.crossfadeDuration * 1000f).toLong() else 0L
        val autoMixMs = if (Settings.shared.autoMixEnabled) 35_000L else 0L
        return maxOf(crossfadeMs, autoMixMs) + SUGGESTION_PREPARE_LEAD_MS
    }

    override fun previewAutoMixTransition(config: AutoMixTransitionConfig) {
        autoMixPreviewJob?.cancel()
        autoMixPreviewJob =
            scope.launch {
                val outgoingSong = player.currentSong.value ?: return@launch
                val outgoingIndex = player.currentMediaItemIndex.value
                val queue = player.songQueue.value
                val nextIndex = outgoingIndex + 1
                var nextSong =
                    queue.getOrNull(nextIndex)
                        ?: if (repeatMode.value == RepeatMode.ALL && queue.size > 1) queue.firstOrNull() else null
                var targetQueueIndex = if (nextIndex <= queue.lastIndex) nextIndex else 0

                if (nextSong == null) {
                    val suggested = suggestedTracks.value.firstOrNull() ?: return@launch
                    val playbackInstanceId = player.playbackInstance.value?.first ?: return@launch
                    suggestedTracks.value = suggestedTracks.value.filterNot { it.id == suggested.id }
                    targetQueueIndex = outgoingIndex + 1
                    editQueue {
                        addToQueue(listOf(suggested), false)
                        val promotedQueue = snapshot()
                        promotedSuggestion =
                            promotedQueue.displayedEntryKeys?.getOrNull(targetQueueIndex)?.let { key ->
                                PromotedSuggestion(playbackInstanceId, promotedQueue.undoIdentity, key, suggested)
                            }
                    }
                    nextSong = suggested
                }

                if (nextSong.id == outgoingSong.id) return@launch

                _autoMixPreviewLoading.value = true
                try {
                    if (!player.isPreparedPlaybackReady(nextSong.id)) {
                        val resource = resolveAudioResource(nextSong)
                        currentCoroutineContext().ensureActive()
                        if (player.currentSong.value?.id != outgoingSong.id) return@launch
                        player.prepareNext(nextSong, resource, targetQueueIndex)
                        var waitedMs = 0L
                        while (!player.isPreparedPlaybackReady(nextSong.id) && waitedMs < 6_000L) {
                            delay(50L)
                            waitedMs += 50L
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (player.isPreparedPlaybackReady(nextSong.id)) {
                        player.startAutoMixPreview(config)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                } finally {
                    _autoMixPreviewLoading.value = false
                }
            }
    }

    override fun stopAutoMixPreview() {
        autoMixPreviewJob?.cancel()
        autoMixPreviewJob = null
        _autoMixPreviewLoading.value = false
        player.stopAutoMixPreview()
    }
    override val canSkipNext: Boolean
        get() = !guestLocked && state.value.canSkipNext(allowSuggestions = !isFiniteQueue || canAutoLoadMore)
    override val canSkipPrevious: Boolean
        get() = !guestLocked && state.value.canSkipPrevious

    private var listenTogether: ListenTogetherManager? = null
    private val wrappedSharedPlayback = MutableStateFlow(false)
    override val wrappedSoundtrackAllowed = wrappedSharedPlayback.map { !it }
    override val playbackCommandGeneration: Long get() = player.playbackCommands.value
    override val playbackCommands = player.playbackCommands
    internal val guestLocked: Boolean get() = listenTogether?.isGuestPlaybackLocked == true
    private val inListenTogether: Boolean get() = listenTogether?.isInRoom?.value == true

    internal fun bindListenTogether(manager: ListenTogetherManager) {
        listenTogether = manager
        player.isListenTogetherGuest = { manager.isGuestPlaybackLocked }
        player.isListenTogetherActive = { manager.isInRoom.value }
        scope.launch {
            combine(manager.isInRoom, manager.roomRequestPending, manager.persistedRoomSession) { active, pending, persisted ->
                active || pending || persisted
            }.collect { wrappedSharedPlayback.value = it }
        }
        scope.launch {
            combine(manager.role, manager.isInRoom) { _, active -> active }.collect { active ->
                if (active) {
                    preResolveJob?.cancel()
                    preResolveKey = null
                    player.cancelCrossfadeTransition()
                    revokePromotedSuggestion()
                    sleepTimerController.cancel()
                } else if (pendingPlayback.value == null && player.loadError.value == null) {
                    playbackError.value = null
                }
                player.updateRemotePlaybackLock()
                player.updateRemoteSkipAvailability(!guestLocked && canSkipNext, !guestLocked && canSkipPrevious)
            }
        }
        scope.launch {
            combine(manager.role, manager.isInRoom, snapshotFlow { Settings.shared.listenTogetherEnabled }) { role, active, enabled ->
                listenTogetherControls(enabled, role, active).playbackLocked
            }.distinctUntilChanged().collect { locked ->
                if (locked && (isVideoModeActive.value || isVideoResolving.value || videoModeJob?.isActive == true)) {
                    videoModeRequestId++
                    videoModeJob?.cancel()
                    clearVideoMode(preservePrewarm = false, restoreAudio = true)
                }
            }
        }
    }

    private val scrobbleManager = ScrobbleManager(scope)
    private val podcastProgress =
        PodcastPlaybackProgress(
            CoroutineScope(scope.coroutineContext + persistenceDispatcher),
            save = { song, position, duration, metadata ->
                PodcastLibrary.updatePlaybackPosition(database, song, position, duration, metadata)
            },
            onError = { Logger.e("IosPlaybackController", "Failed to persist podcast progress", it) },
        )

    private val persistenceJson =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    private val checkpointPersistence =
        QueueCheckpointPersistence(
            writeQueue = { Settings.shared.persistentPlaybackState = it },
            writePosition = { Settings.shared.persistentPlaybackPosition = it },
        )

    private data class CheckpointWrite(
        val state: QueuePlaybackState?,
        val completion: CompletableDeferred<Unit>,
    )

    private val checkpointRequests = Channel<CheckpointWrite>(Channel.UNLIMITED)
    private val checkpointWriter =
        scope.launch(persistenceDispatcher) {
            suspend fun persistBatch(first: CheckpointWrite) {
                var latest = first
                val completions = mutableListOf(first.completion)
                while (true) {
                    val next = checkpointRequests.tryReceive().getOrNull() ?: break
                    latest = next
                    completions += next.completion
                }
                try {
                    checkpointPersistence.persist(latest.state)
                    completions.forEach { it.complete(Unit) }
                } catch (error: Exception) {
                    completions.forEach { it.completeExceptionally(error) }
                    logIosPlaybackError("Playback checkpoint failed", error)
                    Logger.w("IosPlaybackController", "Playback checkpoint failed type=${error::class.simpleName}")
                }
            }
            try {
                for (write in checkpointRequests) persistBatch(write)
            } finally {
                checkpointRequests.close()
                withContext(NonCancellable) {
                    checkpointRequests.tryReceive().getOrNull()?.let { persistBatch(it) }
                }
            }
        }

    private fun submitCheckpoint(state: QueuePlaybackState?): CompletableDeferred<Unit> {
        val completion = CompletableDeferred<Unit>()
        if (checkpointRequests.trySend(CheckpointWrite(state, completion)).isFailure) completion.cancel()
        return completion
    }

    private data class PendingPlayback(
        val generation: Long,
        val song: SongItem,
        val queueSnapshot: MusicQueueSnapshot,
        val startPositionMs: Long,
        val isLoading: Boolean = true,
        val startPlaying: Boolean = true,
    ) {
        val queue: List<SongItem>
            get() = queueSnapshot.displayedItems
        val index: Int
            get() = queueSnapshot.currentIndex
    }

    private val baseState =
        combine(
            player.currentSong,
            player.isPlaying,
            player.currentPosition,
            player.duration,
            player.songQueue,
        ) { song, isPlaying, position, duration, queue ->
            PlaybackUiState(song, isPlaying, position, duration, queue)
        }.combine(player.bufferedPosition) { state, buffered ->
            state.copy(bufferedPositionMs = buffered)
        }.combine(player.currentPlaybackResource) { state, resource ->
            val tapAvailable = canUseIosAudioProcessingTap(resource, resource?.url.orEmpty())
            state.copy(
                isAudioProcessingAvailable = tapAvailable,
                isVocalControlAvailable = tapAvailable,
                playbackResource = resource,
            )
        }.combine(player.playbackSpeed) { state, speed ->
            state.copy(playbackSpeed = speed)
        }.combine(player.playbackPitch) { state, pitch ->
            state.copy(playbackPitch = pitch)
        }.combine(player.isPitchProcessingAvailable) { state, available ->
            state.copy(isPitchProcessingAvailable = available)
        }.combine(player.vocalLevel) { state, vocal ->
            state.copy(vocalLevel = vocal)
        }.combine(player.isWaitingToPlay) { state, waiting ->
            state.copy(isLoading = waiting && state.isPlaying)
        }
    private val pendingPlayback = MutableStateFlow<PendingPlayback?>(null)
    private val activeSong: SongItem?
        get() = pendingPlayback.value?.song ?: player.currentSong.value
    private val activeQueue: List<SongItem>
        get() = pendingPlayback.value?.queue ?: player.songQueue.value
    private val activeIndex: Int
        get() = pendingPlayback.value?.index ?: player.currentMediaItemIndex.value
    private val failureSkipBudget = PlaybackFailureSkipBudget()
    private val playbackError = MutableStateFlow<PlaybackError?>(null)
    private val canApplyListenTogetherPlayback: Boolean
        get() {
            if (!guestLocked) return true
            val roomTrackId =
                listenTogether
                    ?.roomState
                    ?.value
                    ?.currentTrack
                    ?.id ?: return false
            val pending = pendingPlayback.value
            if (pending != null) return pending.isLoading && pending.song.id == roomTrackId
            return player.currentSong.value?.id == roomTrackId &&
                player.currentPlaybackResource.value?.videoId == roomTrackId &&
                playbackError.value == null && player.loadError.value == null
        }
    private val isShuffled = MutableStateFlow(player.isShuffleEnabled)
    private val repeatMode = MutableStateFlow(RepeatMode.OFF)
    private val externalControllerPlayback = MutableStateFlow<DcLocalPlaybackState?>(null)
    override val playbackVolume: StateFlow<Float> =
        combine(player.volume, externalControllerPlayback) { localVolume, remote -> remote?.volume ?: localVolume }
            .stateIn(scope, SharingStarted.Eagerly, player.volume.value)
    private var deviceConnectRemote: DeviceConnectRemote? = null
    private var deviceConnectRecommendationsLocked = false
    private var deviceConnectApplyGeneration = 0L
    private var appliedDeviceConnectSessionId: String? = null
    private var appliedDeviceConnectTrackRevision: Long? = null

    @Volatile private var explicitDeviceConnectRadioRequestGeneration = 0L
    private var appliedExplicitDeviceConnectRadioRequestGeneration = 0L
    private val queueTitle = MutableStateFlow<String?>(null)
    private val queueChips = MutableStateFlow<List<RadioQueueChip>>(emptyList())
    private val isQueueLoading = MutableStateFlow(false)
    private val suggestedTracks = MutableStateFlow<List<SongItem>>(emptyList())
    private val videoPlaybackResource = MutableStateFlow<PlaybackResource?>(null)
    private val videoPositionMap = MutableStateFlow<CounterpartPositionMap?>(null)
    private val isVideoModeActive = MutableStateFlow(false)
    private val isUsingVideoAudioTrack = MutableStateFlow(false)
    private val isVideoResolving = MutableStateFlow(false)
    private var videoModeJob: Job? = null
    private var videoAudioRestoreJob: Job? = null
    private var videoModeRequestId = 0L
    private var videoModeSongId: String? = null
    private val failedVideoResourceIds = mutableSetOf<String>()
    private val videoFallbackCandidates = ArrayDeque<PlaybackResource>()
    private var videoFallbackSongId: String? = null
    private var deferredVideoModeSongId: String? = null
    private var videoSurfacePlayer: IosMusicVideoSurfacePlayer? = null
    private var videoSurfaceUrl: String? = null
    private var videoSurfaceHeaders: Map<String, String>? = null

    private data class OriginalAudioBackup(
        val songId: String,
        val resource: PlaybackResource,
        val positionMap: CounterpartPositionMap?,
    )

    private var originalAudioBackup: OriginalAudioBackup? = null

    private data class PrewarmedMusicVideo(
        val songId: String,
        val candidates: List<PlaybackResource>,
        val positionMap: CounterpartPositionMap?,
        val createdAtMs: Long,
    )

    private var prewarmedVideo: PrewarmedMusicVideo? = null
    private var videoPrewarmJob: Job? = null
    private var videoPrewarmSongId: String? = null
    private var videoPrewarmDeferred: CompletableDeferred<PrewarmedMusicVideo?>? = null

    private val coreState =
        combine(baseState, player.currentMediaItemIndex, pendingPlayback, playbackError) { base, index, pending, error ->
            base.copy(
                currentSong = pending?.song ?: base.currentSong,
                isPlaying = base.isPlaying && pending == null,
                positionMs = pending?.startPositionMs ?: base.positionMs,
                bufferedPositionMs = if (pending != null) 0L else base.bufferedPositionMs,
                durationMs = if (pending != null) (pending.song.duration?.times(1000L) ?: 0L) else base.durationMs,
                queue = pending?.queue ?: base.queue,
                currentQueueIndex = pending?.index ?: index,
                isLoading = pending?.isLoading == true || (pending == null && base.isLoading),
                error = error,
            )
        }

    private val extendedState =
        combine(coreState, queueTitle, queueChips, isQueueLoading, suggestedTracks) { base, title, chips, loading, suggested ->
            base.copy(queueTitle = title, queueChips = chips, isQueueLoading = loading, suggestedTracks = suggested)
        }.combine(videoPlaybackResource) { state, resource -> state.copy(videoPlaybackResource = resource) }
            .combine(videoPositionMap) { state, positionMap -> state.copy(videoPositionMap = positionMap) }
            .combine(isVideoModeActive) { state, active -> state.copy(isVideoModeActive = active) }
            .combine(isUsingVideoAudioTrack) { state, usingVideoAudio ->
                state.copy(retimeLyricsOnVideoMode = usingVideoAudio)
            }.combine(isVideoResolving) { state, resolving -> state.copy(isVideoResolving = resolving) }

    private val sleepTimerPlayer =
        object : SleepTimerPlayer {
            override val isAvailable: Boolean
                get() = player.currentSong.value != null
            override val currentPositionMs: Long
                get() = player.currentPositionMs()
            override val durationMs: Long
                get() = player.duration.value
            override val playbackProgress = player.sleepTimerProgress
            override var pauseAtEndOfMediaItems: Boolean = false

            override fun pause() {
                player.pause()
            }

            override fun cancelCrossfadeTransition() {
                preResolveJob?.cancel()
                preResolveKey = null
                player.cancelCrossfadeTransition()
                revokePromotedSuggestion()
            }

            override fun setSleepTimerGain(gain: Float) {
                player.setSleepTimerGain(gain)
            }
        }

    private val sleepTimerController = SleepTimerController(scope, sleepTimerPlayer)

    override val state: StateFlow<PlaybackUiState> =
        combine(
            extendedState,
            isShuffled,
            repeatMode,
            sleepTimerController.state,
            externalControllerPlayback,
        ) { base, shuffled, repeat, sleepState, controllerPlayback ->
            val localState =
                base.copy(
                    isShuffled = shuffled,
                    repeatMode = repeat,
                    sleepTimerState = sleepState,
                )
            controllerPlayback?.let { remote ->
                val remoteSong = remote.queue.displayedItems.getOrNull(remote.queue.currentIndex)
                localState.copy(
                    currentSong = remoteSong,
                    isPlaying = remote.playing,
                    positionMs = remote.positionMs,
                    durationMs = remote.durationMs,
                    queue = remote.queue.displayedItems,
                    currentQueueIndex = remote.queue.currentIndex,
                    isShuffled = remote.queue.isShuffled,
                    repeatMode = remote.repeatMode.toIosRepeatMode(),
                    isLoading = remoteSong != null && !remote.ready,
                    error = null,
                    queueTitle = remote.title,
                    suggestedTracks = emptyList(),
                    playbackSpeed = remote.speed,
                    playbackPitch = remote.pitch ?: localState.playbackPitch,
                    playbackResource = null,
                    videoPlaybackResource = null,
                    isVideoModeActive = false,
                    isVideoResolving = false,
                )
            } ?: localState
        }.stateIn(scope, SharingStarted.Eagerly, PlaybackUiState())

    private var resolveJob: Job? = null
    private val audioRecovery = IosAudioRecovery()

    override fun currentPositionMs(): Long =
        externalControllerPlayback.value?.positionMs ?: pendingPlayback.value?.startPositionMs ?: player.currentPositionMs()

    internal fun bindDeviceConnect(remote: DeviceConnectRemote): DeviceConnectPlaybackPort {
        deviceConnectPlaybackPort.revive()
        deviceConnectRemote = remote
        return deviceConnectPlaybackPort
    }

    internal fun unbindDeviceConnect(remote: DeviceConnectRemote) {
        if (deviceConnectRemote !== remote) return
        val wasFollowing = remote.isFollowing
        deviceConnectApplyGeneration++
        deviceConnectPlaybackPort.release()
        deviceConnectRemote = null
        externalControllerPlayback.value = null
        deviceConnectRecommendationsLocked = false
        if (wasFollowing) player.pause()
        player.setAudioOutputEnabled(true)
        player.setExternalReportingEnabled(true)
        scrobbleManager.setReportingEnabled(true, player.currentSong.value, player.isPlaying.value)
    }

    private fun currentDeviceConnectQueue(): MusicQueueSnapshot =
        (externalControllerPlayback.value?.queue ?: pendingPlayback.value?.queueSnapshot ?: player.queueSnapshot()).forDeviceConnect()

    private fun interceptDeviceConnect(
        command: DcPlaybackCommand,
        expectedQueue: MusicQueueSnapshot = currentDeviceConnectQueue(),
    ): Boolean =
        deviceConnectRemote?.intercept(command, expectedQueue = expectedQueue) == true

    private val deviceConnectPlaybackPort =
        object : DeviceConnectPlaybackPort {
            @Volatile private var released = false

            fun release() {
                released = true
            }

            fun revive() {
                released = false
            }

            override fun onExplicitRadioRequest() {
                explicitDeviceConnectRadioRequestGeneration++
            }

            override val canStartDefaultPlayback: Boolean
                get() = !inListenTogether && !guestLocked

            override suspend fun snapshot(): DcLocalPlaybackState =
                withContext(Dispatchers.Main) {
                    check(!released)
                    externalControllerPlayback.value?.let { return@withContext it.copy(positionMs = it.positionMs.coerceAtLeast(0L)) }
                    val pending = pendingPlayback.value
                    val song = pending?.song ?: player.currentSong.value
                    val queue = pending?.queueSnapshot ?: player.queueSnapshot()
                    DcLocalPlaybackState(
                        queue = queue.forDeviceConnect(),
                        title = queueTitle.value,
                        repeatMode = repeatMode.value.toDeviceConnectRepeatMode(),
                        playing = pending?.startPlaying ?: player.wantsPlayback,
                        positionMs = (pending?.startPositionMs ?: player.currentPositionMs()).coerceAtLeast(0L),
                        durationMs =
                            pending?.song?.duration?.times(1_000L)
                                ?: player.duration.value,
                        speed = player.playbackSpeed(),
                        pitch = player.playbackPitch.value,
                        ready =
                            song != null && pending == null && player.currentPlaybackResource.value != null &&
                                player.loadError.value == null && player.currentSong.value?.id == song.id,
                        finite = isFiniteQueue,
                        scrobbleSession = scrobbleManager.session(),
                        volume = player.volume.value,
                        explicitRadioQueue = radioExplicitFeed,
                        recommendationsLocked = deviceConnectRecommendationsLocked,
                    )
                }

            override suspend fun apply(
                snapshot: DcPlaybackSnapshot,
                positionMs: Long,
                shouldCommit: () -> Boolean,
            ) = withContext(Dispatchers.Main) {
                if (released || !shouldCommit() || guestLocked) return@withContext
                val desired = snapshot.playback
                val desiredQueue = desired.queue
                val song = desiredQueue.displayedItems.getOrNull(desiredQueue.currentIndex)
                if (song != null && (song.isLocal || song.id.startsWith("local_"))) {
                    throw IllegalStateException("Device Connect cannot play a local-only iOS track")
                }
                val previousQueue = player.queueSnapshot()
                val queueChanged = !sameDcQueue(previousQueue.forDeviceConnect(), desiredQueue)
                val currentIndexChanged = previousQueue.currentIndex != desiredQueue.currentIndex
                val currentResourceId = player.currentPlaybackResource.value?.let { it.musicVideoId ?: it.videoId }
                val trackChanged =
                    song == null || currentResourceId == null || currentResourceId != song.id ||
                        player.currentSong.value?.id != song.id ||
                        (appliedDeviceConnectSessionId == snapshot.sessionId &&
                            appliedDeviceConnectTrackRevision != snapshot.trackRevision) ||
                        (appliedDeviceConnectSessionId == null && !queueChanged && currentIndexChanged)
                val explicitRadioRequestGeneration = explicitDeviceConnectRadioRequestGeneration
                val wasExplicitRadioRequest =
                    explicitRadioRequestGeneration != appliedExplicitDeviceConnectRadioRequestGeneration
                val seedId = desiredQueue.originalItems.firstOrNull()?.id
                val resetRadioState =
                    appliedDeviceConnectSessionId != snapshot.sessionId ||
                        desired.finite != isFiniteQueue || seedId != currentRadioSeedId ||
                        desired.explicitRadioQueue != radioExplicitFeed ||
                        desired.recommendationsLocked != deviceConnectRecommendationsLocked || wasExplicitRadioRequest
                val startedAt = TimeSource.Monotonic.markNow()
                fun targetPosition(): Long {
                    val elapsed =
                        if (desired.playing) {
                            (startedAt.elapsedNow().inWholeMilliseconds * desired.speed).toLong().coerceAtLeast(0L)
                        } else {
                            0L
                        }
                    val target = (positionMs + elapsed).coerceAtLeast(0L)
                    return desired.durationMs.takeIf { it > 0L }?.let(target::coerceAtMost) ?: target
                }

                deviceConnectApplyGeneration++
                val applyGeneration = deviceConnectApplyGeneration
                externalControllerPlayback.value = null
                if (resetRadioState) {
                    radioJob?.cancel()
                    radioJob = null
                    radioContinuation = null
                    currentRadioPlaylistId = null
                    currentRadioParams = null
                    deferredRadioBootstrap = false
                    queueChips.value = emptyList()
                    suggestedTracks.value = emptyList()
                    isQueueLoading.value = false
                    currentRadioSeedId = seedId
                }
                deviceConnectRecommendationsLocked = desired.recommendationsLocked
                radioExplicitFeed = desired.explicitRadioQueue
                isFiniteQueue = desired.finite
                isShuffled.value = desiredQueue.isShuffled
                repeatMode.value = desired.repeatMode.toIosRepeatMode()
                queueTitle.value = desired.title
                if (trackChanged || queueChanged || resetRadioState) {
                    preResolveJob?.cancel()
                    preResolveKey = null
                    player.cancelCrossfadeTransition()
                    promotedSuggestion = null
                }
                Settings.shared.playbackSpeed = desired.speed
                player.setPlaybackSpeed(desired.speed)
                desired.pitch?.let {
                    Settings.shared.playbackPitch = it
                    player.setPlaybackPitch(it)
                }

                if (song == null) {
                    ++requestGeneration
                    resolveJob?.cancel()
                    pendingPlayback.value = null
                    player.restoreQueue(desiredQueue)
                    player.stop()
                    queueTitle.value = null
                    savePlaybackState()
                    appliedDeviceConnectSessionId = snapshot.sessionId
                    appliedDeviceConnectTrackRevision = snapshot.trackRevision
                    return@withContext
                }

                if (trackChanged) {
                    val requested =
                        requestPlayback(
                            requestedSong = song,
                            queue = desiredQueue.displayedItems,
                            index = desiredQueue.currentIndex,
                            startPositionMs = positionMs,
                            startPlaying = desired.playing,
                            preserveShuffle = false,
                            queueSnapshotOverride = desiredQueue,
                        ) ?: throw IllegalStateException("Device Connect queue has no playable current track")
                    val requestGeneration = requestGeneration
                    val job = resolveJob
                    job?.join()
                    if (released || applyGeneration != deviceConnectApplyGeneration || !shouldCommit()) return@withContext
                    if (requestGeneration != this@IosPlaybackController.requestGeneration ||
                        pendingPlayback.value != null || player.loadError.value != null ||
                        player.currentSong.value?.id != requested.id || player.currentPlaybackResource.value == null
                    ) {
                        throw IllegalStateException("iOS could not load the Device Connect track")
                    }
                    player.restoreQueue(desiredQueue)
                } else if (queueChanged || currentIndexChanged) {
                    player.restoreQueue(desiredQueue)
                }

                if (released || applyGeneration != deviceConnectApplyGeneration || !shouldCommit()) return@withContext
                val target = targetPosition()
                if (kotlin.math.abs(player.currentPositionMs() - target) > 150L) player.seekTo(target)
                if (desired.playing) player.resume() else player.pause()
                appliedDeviceConnectSessionId = snapshot.sessionId
                appliedDeviceConnectTrackRevision = snapshot.trackRevision
                player.setExternalReportingEnabled(true)
                scrobbleManager.setReportingEnabled(
                    enabled = true,
                    song = song,
                    playing = desired.playing,
                    session = desired.scrobbleSession,
                )
                if (
                    resetRadioState && !desired.finite && !desired.recommendationsLocked &&
                    (wasExplicitRadioRequest || desired.explicitRadioQueue || song.startsRadio)
                ) {
                    bootstrapRecommendations(song.id)
                    radioExplicitFeed = desired.explicitRadioQueue
                }
                appliedExplicitDeviceConnectRadioRequestGeneration = explicitRadioRequestGeneration
                savePlaybackState()
            }

            override suspend fun setControllerPlayback(
                playback: DcLocalPlaybackState?,
                provisional: Boolean,
            ) = withContext(Dispatchers.Main) {
                if (released) return@withContext
                val previous = externalControllerPlayback.value
                if (playback != null) {
                    if (deviceConnectRemote?.isFollowing == true) player.pause()
                    if (previous == null) {
                        takeListeningRecord(listeningSession)?.let(::recordListeningPlay)
                        takeListeningRecord(crossfadeOutgoingListeningSession)?.let(::recordListeningPlay)
                        listeningSession = null
                        crossfadeOutgoingListeningSession = null
                        crossfadeScrobbleSnapshot = null
                        preResolveJob?.cancel()
                        preResolveKey = null
                        player.cancelCrossfadeTransition()
                    }
                    val song = playback.queue.displayedItems.getOrNull(playback.queue.currentIndex)
                    deviceConnectRecommendationsLocked = playback.recommendationsLocked
                    isShuffled.value = playback.queue.isShuffled
                    repeatMode.value = playback.repeatMode.toIosRepeatMode()
                    queueTitle.value = playback.title
                    externalControllerPlayback.value = playback
                    scrobbleManager.setReportingEnabled(false, song, playback.playing, playback.scrobbleSession)
                } else {
                    externalControllerPlayback.value = null
                    deviceConnectRecommendationsLocked = false
                    if (previous != null) {
                        repeatMode.value = RepeatMode.OFF
                        queueTitle.value = null
                    }
                }
            }

            override suspend fun setPlaying(playing: Boolean) =
                withContext(Dispatchers.Main) {
                    if (released) return@withContext
                    if (playing) player.resume() else player.pause()
                }

            override suspend fun seekTo(positionMs: Long) =
                withContext(Dispatchers.Main) {
                    if (!released) player.seekTo(positionMs.coerceAtLeast(0L))
                }

            override suspend fun setSpeed(speed: Float) =
                withContext(Dispatchers.Main) {
                    if (!released) {
                        Settings.shared.playbackSpeed = speed
                        player.setPlaybackSpeed(speed)
                    }
                }

            override suspend fun setVolume(volume: Float) =
                withContext(Dispatchers.Main) {
                    if (!released) {
                        Settings.shared.volume = volume.coerceIn(0f, 1f)
                        player.setVolume((Settings.shared.volume * 100f).toInt())
                    }
                }

            override suspend fun setAudioOutputEnabled(enabled: Boolean) =
                withContext(Dispatchers.Main) {
                    if (!released) player.setAudioOutputEnabled(enabled)
                }

            override suspend fun extendQueue(shouldCommit: () -> Boolean): DcLocalPlaybackState? =
                withContext(Dispatchers.Main) {
                    if (released || !shouldCommit() || externalControllerPlayback.value != null || isFiniteQueue ||
                        deviceConnectRecommendationsLocked
                    ) {
                        return@withContext null
                    }
                    radioJob?.join()
                    if (released || !shouldCommit()) return@withContext null
                    val additions = suggestedTracks.value
                    if (additions.isEmpty()) return@withContext null
                    editQueue { addToQueue(additions, preventDuplicates = false) }
                    suggestedTracks.value = emptyList()
                    if (!released && shouldCommit()) snapshot() else null
                }

            override suspend fun acknowledge(snapshot: DcPlaybackSnapshot) =
                withContext(Dispatchers.Main) {
                    if (!released && player.currentPlaybackResource.value != null && player.loadError.value == null) {
                        appliedDeviceConnectSessionId = snapshot.sessionId
                        appliedDeviceConnectTrackRevision = snapshot.trackRevision
                    }
                }

            override fun setExternalReportingEnabled(
                enabled: Boolean,
                session: DcScrobbleSession?,
            ) {
                scope.launch(Dispatchers.Main) {
                    if (released) return@launch
                    val song = externalControllerPlayback.value?.queue?.displayedItems?.getOrNull(externalControllerPlayback.value?.queue?.currentIndex ?: -1)
                        ?: player.currentSong.value
                    player.setExternalReportingEnabled(enabled)
                    scrobbleManager.setReportingEnabled(enabled, song, player.isPlaying.value, session)
                }
            }
        }

    private var audioQualityReloadJob: Job? = null
    private var preResolveJob: Job? = null
    private val recommendationHistory = RadioRecommendationHistory()
    private var radioJob: Job? = null
    private var radioContinuation: String? = null
    private var radioContinuationClassic: Boolean = Settings.shared.classicRecommendations
    private var radioExplicitFeed = false
    private var deferredRadioBootstrap = false
    private var currentRadioSeedId: String? = null
    private var currentRadioPlaylistId: String? = null
    private var currentRadioParams: String? = null
    private var isFiniteQueue = false
    private var recommendationsSongsOnly = false
    private val canAutoLoadMore: Boolean
        get() =
            Settings.shared.autoLoadMore &&
                deviceConnectRemote?.isFollowing != true && externalControllerPlayback.value == null &&
                !deviceConnectRecommendationsLocked &&
                repeatMode.value != RepeatMode.ONE &&
                !(repeatMode.value == RepeatMode.ALL && Settings.shared.disableLoadMoreWhenRepeatAll)
    private var preResolveKey: String? = null
    private var promotedSuggestion: PromotedSuggestion? = null
    private var requestGeneration = 0L

    private data class ListeningSession(
        var instanceId: Long,
        var song: SongItem,
        val clock: ListeningHistoryClock,
    )

    private data class CrossfadeScrobbleSnapshot(
        val song: SongItem,
        val session: DcScrobbleSession?,
        val startedAt: TimeMark,
    )

    private data class DeviceConnectQueueUndo(
        val removals: List<QueueRemoval>,
        val before: MusicQueueSnapshot,
        val after: MusicQueueSnapshot,
        val sessionId: String?,
        val queueRevision: Long?,
    ) {
        fun isCurrent(
            queue: MusicQueueSnapshot,
            currentSessionId: String?,
            currentQueueRevision: Long?,
        ): Boolean =
            sessionId == currentSessionId && after.currentIndex == queue.currentIndex &&
                if (sessionId == null) after == queue else queueRevision == currentQueueRevision

        fun originalRemovalIndices(): Set<Int> {
            val remaining = before.displayedItems.indices.toMutableList()
            return buildSet {
                removals.forEach { removal ->
                    removal.items.sortedByDescending { it.index }.forEach { add(remaining.removeAt(it.index)) }
                }
            }
        }

        fun append(
            removal: QueueRemoval,
            before: MusicQueueSnapshot,
            after: MusicQueueSnapshot,
            currentSessionId: String?,
            currentQueueRevision: Long?,
        ): DeviceConnectQueueUndo =
            if (isCurrent(before, currentSessionId, currentQueueRevision)) {
                copy(removals = removals + removal, after = after, queueRevision = currentQueueRevision?.plus(1L))
            } else {
                DeviceConnectQueueUndo(
                    listOf(removal),
                    before,
                    after,
                    currentSessionId,
                    currentQueueRevision?.plus(1L),
                )
            }
    }

    private var deviceConnectQueueUndo: DeviceConnectQueueUndo? = null
    private var listeningSession: ListeningSession? = null
    private var crossfadeOutgoingListeningSession: ListeningSession? = null
    private var crossfadeScrobbleSnapshot: CrossfadeScrobbleSnapshot? = null
    private var queuedContinuePlayback: Job? = null

    init {
        player.playbackCache = audioStorage?.playbackCache
        player.onRemotePlay = {
            val deviceRemote = deviceConnectRemote
            if (deviceRemote?.intercept(DcPlaybackCommand(DcPlaybackAction.PLAY), expectedQueue = currentDeviceConnectQueue()) == true) {
                true
            } else {
                Settings.shared.pendingContinuePlayback = false
                val pending = pendingPlayback.value
                if (pending != null && pending.isLoading) {
                    if (!pending.startPlaying) {
                        pendingPlayback.value = pending.copy(startPlaying = true)
                        savePlaybackState()
                    }
                    true
                } else if (queuedContinuePlayback?.isActive == true) {
                    true
                } else if (pending != null || (player.currentPlaybackResource.value == null && activeSong != null)) {
                    togglePlayPause()
                    true
                } else {
                    false
                }
            }
        }
        player.onRemotePause = {
            val deviceRemote = deviceConnectRemote
            if (deviceRemote?.intercept(DcPlaybackCommand(DcPlaybackAction.PAUSE), expectedQueue = currentDeviceConnectQueue()) == true) {
                true
            } else {
                val cancelledQueued = queuedContinuePlayback?.isActive == true
                queuedContinuePlayback?.cancel()
                queuedContinuePlayback = null
                val pending = pendingPlayback.value?.takeIf { it.startPlaying }
                if (pending != null) pendingPlayback.value = pending.copy(startPlaying = false)
                val handled = cancelledQueued || pending != null
                if (handled) savePlaybackState()
                handled
            }
        }
        player.onRemoteToggle = {
            val action =
                if (externalControllerPlayback.value?.playing ?: player.isPlaying.value) {
                    DcPlaybackAction.PAUSE
                } else {
                    DcPlaybackAction.PLAY
                }
            deviceConnectRemote?.intercept(DcPlaybackCommand(action), expectedQueue = currentDeviceConnectQueue()) == true
        }
        player.onRemoteSkip = { next ->
            deviceConnectRemote?.intercept(
                DcPlaybackCommand(if (next) DcPlaybackAction.NEXT else DcPlaybackAction.PREVIOUS),
                expectedQueue = currentDeviceConnectQueue(),
            ) == true
        }
        restorePersistedPlayback()
        scope.launch {
            merge(
                player.currentSong.map { true },
                player.currentMediaItemIndex.map { true },
                player.songQueue.map { false },
                player.isPlaying.map { false },
                player.duration.map { false },
                player.currentPlaybackResource.map { false },
                player.playbackSpeed.map { false },
                player.playbackPitch.map { false },
                player.volume.map { false },
                pendingPlayback.map { true },
                repeatMode.map { false },
                isShuffled.map { false },
                queueTitle.map { false },
            ).collect { trackChanged ->
                deviceConnectRemote?.localStateChanged(trackChanged)
            }
        }
        scope.launch {
            player.isPlaying.collect { playing ->
                if (playing) Settings.shared.pendingContinuePlayback = false
            }
        }
        scope.launch {
            snapshotFlow { Settings.shared.pendingContinuePlayback }
                .distinctUntilChanged()
                .drop(1)
                .collect { pending ->
                    if (!pending) savePlaybackState()
                }
        }
        scope.launch {
            snapshotFlow { Settings.shared.musicVideoPlaybackEnabled }.distinctUntilChanged().collect { enabled ->
                if (!enabled) {
                    videoModeRequestId++
                    videoModeJob?.cancel()
                    clearVideoMode(preservePrewarm = false, restoreAudio = true)
                }
            }
        }
        scope.launch {
            var observedSongId = player.currentSong.value?.id
            player.currentSong.value?.let { startMusicVideoPrewarm(it) }
            player.currentSong.collect { song ->
                val songId = song?.id
                if (songId != observedSongId) {
                    observedSongId = songId
                    if (songId == deferredVideoModeSongId || songId == videoModeSongId) {
                        if (song != null) startMusicVideoPrewarm(song)
                        return@collect
                    }
                    deferredVideoModeSongId = null
                    videoModeRequestId++
                    videoModeJob?.cancel()
                    clearVideoMode(preservePrewarm = false)
                    if (song != null) startMusicVideoPrewarm(song)
                }
            }
        }
        scope.launch {
            sleepTimerController.state.collect { timer ->
                player.setStopAfterSongFade(timer.stopAfterCurrentSong && timer.fadeOut)
            }
        }
        scope.launch {
            val center = NSNotificationCenter.defaultCenter
            val observer =
                center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) {
                    var task = UIBackgroundTaskInvalid

                    fun finish() {
                        if (task != UIBackgroundTaskInvalid) {
                            UIApplication.sharedApplication.endBackgroundTask(task)
                            task = UIBackgroundTaskInvalid
                        }
                    }
                    task = UIApplication.sharedApplication.beginBackgroundTaskWithName("MetrolistPlaybackCheckpoint") { finish() }
                    val checkpoint = savePlaybackState()
                    val podcastWrite = podcastProgress.flush()
                    scope.launch {
                        try {
                            checkpoint.await()
                            podcastWrite?.join()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                        } finally {
                            finish()
                        }
                    }
                }
            val terminationObserver =
                center.addObserverForName(UIApplicationWillTerminateNotification, null, NSOperationQueue.mainQueue) {
                    val checkpoint = savePlaybackState()
                    val podcastWrite = podcastProgress.flush()
                    runBlocking {
                        runCatching { checkpoint.await() }
                        podcastWrite?.join()
                    }
                }
            try {
                awaitCancellation()
            } finally {
                center.removeObserver(observer)
                center.removeObserver(terminationObserver)
            }
        }
        scope.launch {
            TokenlessStreamRenewal.observe(
                player.currentPlaybackResource,
                player.currentPosition,
                isActive = { player.isPlaying.value && pendingPlayback.value == null && !player.isCrossfadeReportingActive.value },
            ) { resource ->
                val song = player.currentSong.value ?: return@observe false
                val instance = player.playbackInstance.value?.first
                val generation = requestGeneration
                val isCurrent = {
                    requestGeneration == generation && player.playbackInstance.value?.first == instance &&
                        player.currentPlaybackResource.value === resource && !player.isCrossfadeReportingActive.value
                }
                TokenlessStreamRenewal.renew(
                    resource,
                    player::currentPositionMs,
                    isCurrent = isCurrent,
                    resolve = { excluded ->
                        resolveIosAudioResource(
                            iosPlaybackAudioQuality(Settings.shared.audioQuality),
                            refresh = true,
                            forceAac = audioRecovery.forceAac(song.id),
                            allowOpusRemux = iosOpusRemuxSupported,
                        ) { quality, _, allowHls ->
                            resolver.resolveRemote(
                                song.id,
                                song
                                    .toContentHints(wantVideo = false)
                                    .withIosAudioCapabilities(allowHls)
                                    .copy(playbackClientOverrideId = null),
                                quality,
                                song,
                                refresh = true,
                                excludedProfiles = excluded + audioRecovery.excludedProfiles(song.id),
                            )
                        }
                    },
                    replace = { fresh -> player.replacePlaybackResourceInBackground(song, fresh, isCurrent) },
                )
            }
        }
        scope.launch {
            var lastAudioQuality = Settings.shared.audioQuality
            snapshotFlow { Settings.shared.audioQuality }.distinctUntilChanged().collect { quality ->
                if (quality == lastAudioQuality) return@collect
                lastAudioQuality = quality
                preResolveJob?.cancel()
                preResolveKey = null
                audioQualityReloadJob?.cancel()
                player.cancelCrossfadeTransition()
                val pending = pendingPlayback.value
                if (pending != null) {
                    requestPlayback(pending.song, pending.queue, pending.index, pending.startPositionMs)
                    return@collect
                }
                val song = player.currentSong.value ?: return@collect
                if (player.currentPlaybackResource.value == null || player.currentPlaybackResource.value?.clientName == "local" ||
                    player.loadError.value != null
                ) {
                    return@collect
                }
                val playbackInstanceId = player.playbackInstance.value?.first ?: return@collect
                audioQualityReloadJob =
                    scope.launch {
                        try {
                            val resource = resolveAudioResource(song)
                            currentCoroutineContext().ensureActive()
                            if (player.playbackInstance.value?.first != playbackInstanceId || player.currentSong.value?.id != song.id) {
                                return@launch
                            }
                            player.replacePlaybackResource(song, resource)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            logIosPlaybackError("Audio quality update failed for ${song.id}", error)
                            Logger.w("IosPlaybackController", "Audio quality update failed id=${song.id} type=${error::class.simpleName}")
                        }
                    }
            }
        }
        scope.launch {
            combine(player.isPlaying, player.currentSong, player.isCrossfadeReportingActive) { playing, song, overlapping ->
                Triple(playing, song, overlapping)
            }.collectLatest { (playing, song, overlapping) ->
                if (!overlapping && crossfadeScrobbleSnapshot == null) scrobbleManager.onPlayerStateChanged(playing, song)
            }
        }
        scope.launch {
            combine(player.currentSong, player.currentPosition, player.isPlaying) { _, _, _ -> Unit }
                .collect { updatePodcastProgress() }
        }
        scope.launch {
            observePlaybackCheckpoints(player.isPlaying, snapshotFlow { Settings.shared.persistentQueue }) {
                try {
                    savePlaybackState().await()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                }
            }
        }
        scope.launch {
            combine(player.isPlaying, player.currentPosition) { playing, position -> position.takeUnless { playing } }
                .distinctUntilChanged()
                .collect { position -> if (position != null) savePlaybackState() }
        }
        scope.launch {
            combine(
                player.songQueue,
                player.currentMediaItemIndex,
                repeatMode,
                pendingPlayback,
                snapshotFlow { Settings.shared.persistentQueue },
            ) { _, _, _, _, _ ->
                savePlaybackState()
            }.collect()
        }
        scope.launch {
            player.queuePlaybackRequests.collect { request ->
                val queue = player.songQueue.value
                val index =
                    player.currentMediaItemIndex.value.takeIf { queue.getOrNull(it) == request.song }
                        ?: queue.indexOfFirst { it === request.song }.takeIf { it >= 0 } ?: queue.indexOf(request.song)
                val resumePositionMs =
                    if ((player.currentPlaybackResource.value == null || player.loadError.value != null) &&
                        player.currentSong.value == request.song
                    ) {
                        player.currentPositionMs()
                    } else {
                        null
                    }
                requestPlayback(request.song, queue, index.coerceAtLeast(0), resumePositionMs)
            }
        }
        scope.launch {
            snapshotFlow { Settings.shared.pauseListenHistory }.collect(::updateListeningHistoryPrivacy)
        }
        scope.launch {
            combine(player.playbackInstance, player.isPlaying, player.isCrossfadeReportingActive) { instance, playing, overlapping ->
                Triple(instance, playing, overlapping)
            }.collect { (instance, playing, overlapping) ->
                if (!overlapping && crossfadeOutgoingListeningSession == null) {
                    updateListeningPlayback(instance, playing)
                } else {
                    listeningSession?.clock?.update(playing, Settings.shared.pauseListenHistory)
                    crossfadeOutgoingListeningSession?.clock?.update(playing, Settings.shared.pauseListenHistory)
                }
            }
        }
        scope.launch {
            player.playbackOverlapEvents.collect(::handlePlaybackOverlapEvent)
        }
        scope.launch {
            snapshotFlow { Settings.shared.skipSilence }.distinctUntilChanged().collect { enabled ->
                if (enabled) {
                    val song = player.currentSong.value ?: return@collect
                    try {
                        audioStorage?.getCachedPlaybackResource(song, allowOpusRemux = iosOpusRemuxSupported)?.let {
                            player.analyzeSilenceFromCache(song, it)
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logIosPlaybackError("Cached audio lookup failed for ${song.id}", error)
                        Logger.w("IosPlaybackController", "Cached audio lookup failed id=${song.id} type=${error::class.simpleName}")
                    }
                }
            }
        }
        val completedPlaybackTargets = mutableMapOf<Long, Pair<SongItem, PlaybackResource>>()
        val completedPlaybackTargetsLock = Mutex()

        fun rememberPlaybackTarget(
            instance: Pair<Long, SongItem>,
            resource: PlaybackResource,
        ) {
            completedPlaybackTargets[instance.first] = instance.second to resource
            while (completedPlaybackTargets.size > 8) completedPlaybackTargets.remove(completedPlaybackTargets.keys.first())
        }
        scope.launch {
            combine(player.playbackInstance, player.currentPlaybackResource) { instance, resource ->
                if (instance != null && resource != null && resource.videoId == instance.second.id) {
                    instance to resource
                } else {
                    null
                }
            }.collect { target ->
                target ?: return@collect
                completedPlaybackTargetsLock.withLock { rememberPlaybackTarget(target.first, target.second) }
            }
        }
        scope.launch {
            var outgoingTarget: Pair<Long, SongItem>? = null
            combine(player.crossfadeCacheInstance, player.isCrossfadeReportingActive) { outgoing, active ->
                outgoing to active
            }.collect { (outgoing, active) ->
                if (outgoing != null) {
                    outgoingTarget = outgoing
                } else if (!active) {
                    val finished = outgoingTarget ?: return@collect
                    outgoingTarget = null
                    if (player.playbackInstance.value?.first == finished.first) return@collect
                    val target =
                        completedPlaybackTargetsLock.withLock { completedPlaybackTargets.remove(finished.first) }
                            ?: return@collect
                    scope.launch { cachePlaybackAudio(target.first, target.second) }
                }
            }
        }
        scope.launch {
            player.completedPlaybackInstances.collect { completedInstanceId ->
                val target =
                    completedPlaybackTargetsLock.withLock { completedPlaybackTargets.remove(completedInstanceId) }
                        ?: return@collect
                scope.launch { cachePlaybackAudio(target.first, target.second) }
            }
        }
        scope.launch {
            player.onEOF.collect { endedInstanceId ->
                val target =
                    completedPlaybackTargetsLock.withLock { completedPlaybackTargets.remove(endedInstanceId) }
                        ?: return@collect
                scope.launch { cachePlaybackAudio(target.first, target.second) }
            }
        }
        scope.launch {
            var preResolveInstance: Long? = null
            combine(player.playbackInstance, player.currentPosition, player.duration, suggestedTracks) { instance, pos, dur, _ ->
                Triple(instance?.first, pos, dur)
            }.collect { (instance, pos, dur) ->
                // The incoming song's instance is published while the outgoing one is still current.
                // Clear the key so a cancelled fade can prepare the next track again.
                if (player.isCrossfadeReportingActive.value) {
                    preResolveKey = null
                    return@collect
                }
                if (preResolveInstance != instance) {
                    preResolveJob?.cancel()
                    preResolveKey = null
                    preResolveInstance = instance
                }
                val shouldPreResolve =
                    if (Settings.shared.autoMixEnabled) {
                        pos >= 3_000L || pos >= dur - 45_000L
                    } else {
                        pos >= 15_000L || pos >= dur - 30_000L
                    }
                if (externalControllerPlayback.value == null && deviceConnectRemote?.isFollowing != true &&
                    !inListenTogether && !sleepTimerController.isStopAfterCurrentSong && dur > 0L && shouldPreResolve
                ) {
                    val queueState = state.value
                    val queue = queueState.queue
                    val outgoingIndex = queueState.currentQueueIndex
                    val nextIndex = outgoingIndex + 1
                    val nextQueuedSong =
                        queue.getOrNull(nextIndex) ?: if (repeatMode.value == RepeatMode.ALL) queue.firstOrNull() else null
                    val nextSong =
                        nextQueuedSong ?: suggestedTracks.value.firstOrNull().takeIf {
                            repeatMode.value != RepeatMode.ONE && (!isFiniteQueue || canAutoLoadMore)
                        }
                    val nextQueueIndex = if (nextIndex <= queue.lastIndex) nextIndex else 0
                    val playbackInstanceId = instance ?: return@collect
                    val nextSongKey = nextSong?.let { "$playbackInstanceId:$outgoingIndex:$nextQueueIndex:${it.id}" }
                    if (nextSong != null && (nextQueuedSong == null || nextQueueIndex != state.value.currentQueueIndex) &&
                        nextSongKey != preResolveKey
                    ) {
                        preResolveKey = nextSongKey
                        preResolveJob?.cancel()
                        preResolveJob =
                            scope.launch {
                                val expectedCurrentSongId = player.currentSong.value?.id ?: return@launch
                                val expectedIndex = player.currentMediaItemIndex.value
                                var preparedQueueIndex = if (nextIndex <= state.value.queue.lastIndex) nextIndex else 0
                                try {
                                    var resource = resolveAudioResource(nextSong)
                                    currentCoroutineContext().ensureActive()
                                    if (nextSong.isPodcast && PodcastLibrary.resumePosition(
                                            database,
                                            nextSong,
                                            durationMs = resource.durationSeconds?.times(1000L) ?: 0L,
                                        ) > 0L
                                    ) {
                                        return@launch
                                    }
                                    if (nextQueuedSong == null) {
                                        // Queue the suggestion just before the AutoMix / crossfade window so it can be prepared
                                        // and faded into. Earlier promotion would persist an unplayed recommendation.
                                        combine(player.currentPosition, player.duration) { position, duration ->
                                            val leadMs = transitionLeadMs()
                                            (Settings.shared.crossfadeEnabled || Settings.shared.autoMixEnabled) &&
                                                duration > 0L && duration - position <= leadMs
                                        }.first { it }
                                        // Waiting can outlive a signed URL; the resolver reuses only fresh cache entries.
                                        resource = resolveAudioResource(nextSong)
                                        currentCoroutineContext().ensureActive()
                                        if (guestLocked || pendingPlayback.value != null || inListenTogether ||
                                            sleepTimerController.isStopAfterCurrentSong ||
                                            (!Settings.shared.crossfadeEnabled && !Settings.shared.autoMixEnabled) ||
                                            repeatMode.value != RepeatMode.OFF ||
                                            (isFiniteQueue && !canAutoLoadMore) ||
                                            player.playbackInstance.value?.first != playbackInstanceId ||
                                            player.currentSong.value?.id != expectedCurrentSongId ||
                                            player.currentMediaItemIndex.value != expectedIndex ||
                                            expectedIndex != player.songQueue.value.lastIndex ||
                                            suggestedTracks.value.firstOrNull()?.id != nextSong.id
                                        ) {
                                            return@launch
                                        }
                                        suggestedTracks.value = suggestedTracks.value.filterNot { it.id == nextSong.id }
                                        preparedQueueIndex = expectedIndex + 1
                                        editQueue {
                                            addToQueue(listOf(nextSong), false)
                                            val promotedQueue = snapshot()
                                            promotedSuggestion =
                                                promotedQueue.displayedEntryKeys?.getOrNull(preparedQueueIndex)?.let { key ->
                                                    PromotedSuggestion(playbackInstanceId, promotedQueue.undoIdentity, key, nextSong)
                                                }
                                        }
                                        preResolveKey = "$playbackInstanceId:$expectedIndex:$preparedQueueIndex:${nextSong.id}"
                                    }
                                    val wrapsQueue = preparedQueueIndex == 0 && expectedIndex == player.songQueue.value.lastIndex
                                    if (player.playbackInstance.value?.first == playbackInstanceId &&
                                        player.currentSong.value?.id == expectedCurrentSongId &&
                                        player.currentMediaItemIndex.value == expectedIndex &&
                                        player.songQueue.value
                                            .getOrNull(preparedQueueIndex)
                                            ?.id == nextSong.id &&
                                        repeatMode.value != RepeatMode.ONE &&
                                        (!wrapsQueue || repeatMode.value == RepeatMode.ALL)
                                    ) {
                                        player.prepareNext(nextSong, resource, preparedQueueIndex)
                                    }
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (_: Exception) {
                                }
                            }
                    }
                }
            }
        }
        scope.launch {
            combine(
                snapshotFlow {
                    listOf(
                        Settings.shared.autoLoadMore,
                        Settings.shared.disableLoadMoreWhenRepeatAll,
                        Settings.shared.crossfadeEnabled,
                        Settings.shared.autoMixEnabled,
                    )
                },
                repeatMode,
                player.isCrossfadeReportingActive,
            ) { _, mode, overlapping ->
                val transitionsAllowed = Settings.shared.crossfadeEnabled || Settings.shared.autoMixEnabled
                (!transitionsAllowed || mode != RepeatMode.OFF || (isFiniteQueue && !canAutoLoadMore)) to overlapping
            }.distinctUntilChanged()
                .collect { (disallowed, overlapping) ->
                    if (disallowed) {
                        if (!overlapping) revokePromotedSuggestion()
                    } else {
                        preResolveJob?.cancel()
                        preResolveKey = null
                    }
                }
        }
        scope.launch {
            combine(player.playbackInstance, player.currentPosition, player.duration) { instance, position, duration ->
                Triple(instance?.first, position, duration)
            }.collect { (instance, position, duration) ->
                val promoted = promotedSuggestion ?: return@collect
                val leadMs = transitionLeadMs()
                // Replaying an earlier entry or seeking back leaves the preparation window.
                // The extra lead allows small duration corrections before demoting the suggestion.
                if (instance != null &&
                    (
                        instance != promoted.playbackInstanceId ||
                            (duration > 0L && duration - position > leadMs + SUGGESTION_PREPARE_LEAD_MS)
                    ) &&
                    pendingPlayback.value == null &&
                    !player.isCrossfadeReportingActive.value &&
                    player.autoMixPreviewProgress.value == null &&
                    !_autoMixPreviewLoading.value
                ) {
                    revokePromotedSuggestion()
                    preResolveJob?.cancel()
                    preResolveKey = null
                }
            }
        }
        scope.launch {
            combine(player.currentMediaItemIndex, pendingPlayback) { _, pending -> pending?.queueSnapshot ?: player.queueSnapshot() }
                .collect { queue ->
                    val promoted = promotedSuggestion ?: return@collect
                    if (queue.undoIdentity === promoted.queueIdentity &&
                        queue.displayedEntryKeys?.getOrNull(queue.currentIndex) == promoted.entryKey
                    ) {
                        promotedSuggestion = null
                    }
                }
        }
        scope.launch {
            repeatMode.collect { mode ->
                val index = player.currentMediaItemIndex.value
                val lastIndex = player.songQueue.value.lastIndex
                if (mode == RepeatMode.ONE || (mode == RepeatMode.OFF && index == lastIndex)) {
                    preResolveJob?.cancel()
                    preResolveKey = null
                    player.cancelCrossfadeTransition()
                }
            }
        }
        scope.launch {
            combine(state, snapshotFlow { Settings.shared.autoLoadMore to Settings.shared.disableLoadMoreWhenRepeatAll }) { _, _ ->
                (!guestLocked && canSkipNext) to (!guestLocked && canSkipPrevious)
            }.distinctUntilChanged().collect { (next, previous) ->
                player.updateRemoteSkipAvailability(next, previous)
            }
        }
        scope.launch {
            player.transitionRequests.collect { song ->
                scrobbleManager.onPlaybackInstanceStart(song)
                savePlaybackState()
            }
        }
        scope.launch {
            player.nextTrackRequests.collect { if (!guestLocked) skipToNextFromListenTogether() }
        }
        scope.launch {
            player.previousTrackRequests.collect { if (!guestLocked) skipToPreviousFromListenTogether() }
        }
        scope.launch {
            player.seekRequests.collect { (position, relative) ->
                val base = if (relative) pendingPlayback.value?.startPositionMs ?: player.currentPositionMs() else 0L
                seekTo(base + position.coerceIn(-base, Long.MAX_VALUE - base))
            }
        }
        scope.launch {
            player.onEOF.collect { endedPlaybackInstanceId ->
                if (!player.consumePendingEof(endedPlaybackInstanceId)) return@collect
                savePlaybackState()
                if (guestLocked) return@collect
                if (sleepTimerController.isStopAfterCurrentSong) {
                    sleepTimerController.onEndOfMediaItem()
                    return@collect
                }
                deviceConnectRemote?.takeIf { it.isActive }?.let { remote ->
                    remote.playbackEnded()
                    return@collect
                }
                if (pendingPlayback.value != null) return@collect
                if (repeatMode.value == RepeatMode.ONE) {
                    activeSong?.let { requestPlayback(it, activeQueue, activeIndex, startPlaying = true) }
                } else {
                    if (activeIndex == activeQueue.lastIndex && repeatMode.value != RepeatMode.ALL && canAutoLoadMore &&
                        suggestedTracks.value.isEmpty()
                    ) {
                        val generation = requestGeneration
                        val song = player.currentSong.value
                        val index = player.currentMediaItemIndex.value

                        fun completionIsCurrent(): Boolean =
                            generation == requestGeneration && pendingPlayback.value == null && player.playbackInstance.value == null &&
                                player.currentSong.value == song && player.currentMediaItemIndex.value == index

                        radioJob?.join()
                        if (!completionIsCurrent()) return@collect
                        if (suggestedTracks.value.isEmpty() && canAutoLoadMore) {
                            currentRadioSeedId?.let { seedId ->
                                if (radioContinuation != null) {
                                    continueRadioIfNeeded(seedId)
                                } else {
                                    bootstrapRecommendations(seedId, currentRadioPlaylistId, currentRadioParams)
                                }
                                radioJob?.join()
                            }
                        }
                        if (!completionIsCurrent()) return@collect
                    }
                    skipToNextFromListenTogether(startPlaying = true)
                }
            }
        }
        scope.launch {
            combine(
                player.currentMediaItemIndex,
                player.songQueue,
                repeatMode,
                snapshotFlow { Settings.shared.autoLoadMore to Settings.shared.disableLoadMoreWhenRepeatAll },
            ) { idx, q, _, _ -> idx to q }.collect { (idx, q) ->
                if (deferredRadioBootstrap && canAutoLoadMore && radioJob?.isActive != true) {
                    currentRadioSeedId?.let { seedId ->
                        bootstrapRecommendations(seedId, currentRadioPlaylistId, currentRadioParams)
                    }
                }
                if (q.isNotEmpty() && idx >= q.size - 3) {
                    currentRadioSeedId?.let { seedId ->
                        continueRadioIfNeeded(seedId)
                    }
                }
            }
        }
        scope.launch {
            player.sabrPreparationFailures.collect { failure ->
                reportAudioCaptureFailure(failure)
                val song = player.currentSong.value ?: return@collect
                if (song.id != failure.resource.videoId || pendingPlayback.value != null) return@collect
                audioRecovery.select(song.id)
                if (!audioRecovery.retry(failure)) return@collect
                val instance = player.playbackInstance.value?.first
                val current = player.currentPlaybackResource.value
                audioQualityReloadJob?.cancel()
                audioQualityReloadJob =
                    scope.launch {
                        try {
                            val fresh =
                                resolveAudioResource(
                                    song,
                                    skipCachedAudio = true,
                                    refresh = failure.category == PlaybackFailureCategory.URL_EXPIRED,
                                )
                            player.replacePlaybackResourceInBackground(song, fresh) {
                                player.playbackInstance.value?.first == instance && player.currentPlaybackResource.value === current &&
                                    pendingPlayback.value == null
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Logger.w("IosPlaybackController", "SABR preparation recovery failed")
                        }
                    }
            }
        }
        scope.launch {
            player.currentPosition.collect { position ->
                if (player.isPlaying.value) failureSkipBudget.observeProgress(requestGeneration, position)
            }
        }
        scope.launch {
            player.loadError.collect { error ->
                if (error == null) return@collect
                yield()
                if (player.loadError.value == null) return@collect
                val failure = player.audioCaptureFailure
                val pending = pendingPlayback.value
                if (pending?.isLoading == true) return@collect
                val song = pending?.song ?: player.currentSong.value
                if (failure != null && song != null && song.id == failure.resource.videoId &&
                    player.currentPlaybackResource.value === failure.resource && audioRecovery.also { it.select(song.id) }.retry(failure)
                ) {
                    requestPlayback(
                        song,
                        pending?.queue ?: player.songQueue.value,
                        pending?.index ?: player.currentMediaItemIndex.value,
                        pending?.startPositionMs ?: player.currentPositionMs(),
                        startPlaying = pending?.startPlaying ?: failure.startPlaying,
                    )
                } else {
                    handleTerminalPlaybackFailure(
                        pending?.startPlaying ?: player.failedPlaybackWanted,
                        failure?.category ?: player.failedPlaybackCategory,
                    )
                }
            }
        }
    }

    private fun handleTerminalPlaybackFailure(
        wantedPlayback: Boolean,
        category: PlaybackFailureCategory,
    ) {
        val advance =
            !guestLocked &&
                shouldSkipAfterPlaybackFailure(
                    Settings.shared.autoSkipNextOnError,
                    wantedPlayback,
                    PlaybackNetworkStateStore.current.connected,
                    repeatMode.value == RepeatMode.ONE,
                    category,
                ) && failureSkipBudget.tryAdvance(requestGeneration)
        val generation = requestGeneration
        player.pause()
        pendingPlayback.value = pendingPlayback.value?.copy(isLoading = false, startPlaying = false)
        playbackError.value = PlaybackError.STREAM_UNAVAILABLE
        if (advance) {
            scope.launch {
                if (generation == requestGeneration) skipToNextFromListenTogether(startPlaying = true)
            }
        }
    }

    suspend fun resolveAndPlayVideo(videoId: String): Boolean {
        if (guestLocked) return false
        val generation = requestGeneration
        val song = repository().getSongMetadata(videoId)
        currentCoroutineContext().ensureActive()
        if (generation != requestGeneration) throw CancellationException()
        if (song == null) return false
        play(song)
        return true
    }

    private fun localSongChangeStartsPlayback(): Boolean =
        shouldPlayAfterSongChange(
            keepPaused = Settings.shared.keepPausedOnSongChange,
            hasCurrentSong = activeSong != null,
            playbackRequested = pendingPlayback.value?.startPlaying ?: player.wantsPlayback,
        )

    override fun play(
        song: SongItem,
        queue: List<SongItem>,
        songsOnly: Boolean,
    ) {
        val songs = queue.ifEmpty { listOf(song) }
        val index = songs.indexOfFirst { it === song }.takeIf { it >= 0 } ?: songs.indexOf(song).coerceAtLeast(0)
        play(song, if (song.startsRadio) queue else songs, songsOnly, index)
    }

    // Podcast episodes and local files have no YouTube radio, so they stay a finite single-item queue.
    private val SongItem.startsRadio: Boolean get() = !isPodcast && !isLocal && !id.startsWith("local_")

    private fun effectiveRecommendationsSongsOnly(
        seed: SongItem?,
        explicitSongsOnly: Boolean,
    ): Boolean =
        explicitSongsOnly ||
            (Settings.shared.audioQueueExcludeVideos && seed != null && !seed.isVideoSong && !seed.isPodcast)

    private fun play(
        song: SongItem,
        queue: List<SongItem>,
        songsOnly: Boolean,
        index: Int,
        shuffle: Boolean = false,
    ) {
        if (guestLocked) return
        val songs = queue.ifEmpty { listOf(song) }
        if (songs.none { !it.isUnavailable }) return
        val selectedIndex = index.coerceIn(0, songs.lastIndex)
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(
                    action = DcPlaybackAction.REPLACE_QUEUE,
                    songs = songs,
                    index = selectedIndex,
                    title = queueTitle.value,
                    finite = queue.isNotEmpty(),
                    explicitRadioQueue = queue.isEmpty() && song.startsRadio,
                    startPlaying = localSongChangeStartsPlayback(),
                    recommendationsLocked = deviceConnectRecommendationsLocked,
                ),
            )
        ) {
            return
        }
        clearRadioState()
        recommendationsSongsOnly = effectiveRecommendationsSongsOnly(song, songsOnly)
        isFiniteQueue = queue.isNotEmpty()
        val selectedSong = requestPlayback(song, songs, index, startPlaying = localSongChangeStartsPlayback(), shuffle = shuffle) ?: return
        if (queue.size <= 1 && selectedSong.startsRadio) bootstrapRecommendations(selectedSong.id)
    }

    override fun playQueue(
        songs: List<SongItem>,
        startIndex: Int,
        queueTitle: String?,
    ) {
        if (guestLocked) return
        if (songs.none { !it.isUnavailable }) return
        val adjustedIndex = startIndex.coerceIn(0, songs.lastIndex.coerceAtLeast(0))
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(
                    action = DcPlaybackAction.REPLACE_QUEUE,
                    songs = songs,
                    index = adjustedIndex,
                    title = queueTitle,
                    finite = true,
                    repeatMode = repeatMode.value.toDeviceConnectRepeatMode(),
                    startPlaying = localSongChangeStartsPlayback(),
                ),
            )
        ) {
            return
        }
        val seed = songs.getOrNull(adjustedIndex) ?: return
        play(seed, songs, songsOnly = false, index = adjustedIndex)
        this.queueTitle.value = queueTitle
        if (songs.size > 1) activeSong?.let { bootstrapRecommendations(it.id) }
    }

    override fun shuffleQueue(
        songs: List<SongItem>,
        queueTitle: String?,
        songsOnly: Boolean,
    ) {
        if (guestLocked) return
        val playable = songs.filterNot { it.isUnavailable }
        val index = playable.indices.randomOrNull() ?: return
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(
                    action = DcPlaybackAction.REPLACE_QUEUE,
                    songs = playable,
                    index = index,
                    enabled = true,
                    title = queueTitle,
                    finite = true,
                    startPlaying = localSongChangeStartsPlayback(),
                ),
            )
        ) {
            return
        }
        play(playable[index], playable, songsOnly, index, shuffle = true)
        this.queueTitle.value = queueTitle
        if (playable.size > 1) activeSong?.let { bootstrapRecommendations(it.id) }
    }

    override fun togglePlayPause() {
        if (guestLocked) return
        val currentlyPlaying = externalControllerPlayback.value?.playing ?: player.isPlaying.value
        if (interceptDeviceConnect(DcPlaybackCommand(if (currentlyPlaying) DcPlaybackAction.PAUSE else DcPlaybackAction.PLAY))) return
        if (pendingPlayback.value?.isLoading == true) return
        val snapshot = state.value
        if (snapshot.error == null && player.isPlaying.value) {
            player.pause()
        } else if (snapshot.error == null && player.currentPlaybackResource.value != null && player.loadError.value == null) {
            player.resume()
        } else {
            val current = activeSong ?: snapshot.currentSong
            current?.let {
                requestPlayback(
                    it,
                    activeQueue,
                    activeIndex.coerceAtLeast(0),
                    pendingPlayback.value?.startPositionMs ?: player.currentPositionMs(),
                )
            }
        }
    }

    override fun toggleVideoMode() = setVideoMode(!isVideoModeActive.value)

    internal fun currentLivePositionMs(): Long = pendingPlayback.value?.startPositionMs ?: player.currentPositionMs()

    internal fun musicVideoSurfacePlayer(
        url: String,
        headers: Map<String, String>,
    ): IosMusicVideoSurfacePlayer {
        if (videoSurfaceUrl != url || videoSurfaceHeaders != headers) {
            releaseMusicVideoSurfacePlayer()
            videoSurfaceUrl = url
            videoSurfaceHeaders = headers.toMap()
            videoSurfacePlayer = IosMusicVideoSurfacePlayer(url, headers)
        }
        return checkNotNull(videoSurfacePlayer)
    }

    private fun prewarmedVideoIfFresh(songId: String): PrewarmedMusicVideo? {
        val cached = prewarmedVideo ?: return null
        if (cached.songId != songId) return null
        val ageMs = Clock.System.now().toEpochMilliseconds() - cached.createdAtMs
        if (ageMs > MUSIC_VIDEO_PREWARM_TTL_MS) return null
        return cached
    }

    private suspend fun resolveMusicVideoBundle(song: SongItem): PrewarmedMusicVideo? {
        val resolvedVideo =
            if (song.isVideoSong || song.isPodcast) {
                MusicVideoResult.Found(song.id)
            } else {
                withContext(videoPlaybackDispatcher) { musicVideoResolver.resolveMusicVideo(song) } as? MusicVideoResult.Found
            }
        val targetVideoId = resolvedVideo?.videoId ?: song.id
        val videoSong =
            if (targetVideoId == song.id) {
                if (song.isVideoSong) song else song.copy(musicVideoType = MUSIC_VIDEO_TYPE_OMV)
            } else {
                val fetched =
                    withContext(videoPlaybackDispatcher) {
                        videoSongLookup?.invoke(targetVideoId)
                            ?: repository().getSongMetadata(targetVideoId)
                    }
                val base = fetched ?: song.copy(id = targetVideoId, endpointParams = null)
                if (base.isVideoSong) base else base.copy(musicVideoType = MUSIC_VIDEO_TYPE_OMV)
            }

        var candidates = withContext(videoPlaybackDispatcher) { resolveIosVideoCandidates(videoSong) }
        var usedOriginalSongFallback = false
        if (candidates.isEmpty() && videoSong.id != song.id) {
            val fallbackSong = if (song.isVideoSong) song else song.copy(musicVideoType = MUSIC_VIDEO_TYPE_OMV)
            candidates = withContext(videoPlaybackDispatcher) { resolveIosVideoCandidates(fallbackSong) }
            usedOriginalSongFallback = candidates.isNotEmpty()
        }
        val primary = candidates.firstOrNull()
        if (primary == null || !primary.hasDirectVideo) return null
        val positionMap =
            if (usedOriginalSongFallback) {
                null
            } else {
                resolvedVideo?.positionMap ?: primary.musicVideoPositionMap
            }
        val counterpartVideoId = if (usedOriginalSongFallback) null else videoSong.id.takeIf { it != song.id }
        val normalizedCandidates =
            candidates.map { candidate ->
                candidate.copy(
                    videoId = song.id,
                    musicVideoId = counterpartVideoId,
                    musicVideoPositionMap = positionMap,
                )
            }
        return PrewarmedMusicVideo(
            songId = song.id,
            candidates = normalizedCandidates,
            positionMap = positionMap,
            createdAtMs = Clock.System.now().toEpochMilliseconds(),
        )
    }

    private fun startMusicVideoPrewarm(song: SongItem) {
        if (!Settings.shared.musicVideoPlaybackEnabled || guestLocked) return
        if (song.isLocal || song.isUploaded || song.id.startsWith("local_")) return
        if (prewarmedVideoIfFresh(song.id) != null) return
        if (videoPrewarmSongId == song.id && videoPrewarmJob?.isActive == true) return
        videoPrewarmJob?.cancel()
        videoPrewarmDeferred?.cancel()
        videoPrewarmSongId = song.id
        val deferred = CompletableDeferred<PrewarmedMusicVideo?>()
        videoPrewarmDeferred = deferred
        videoPrewarmJob =
            scope.launch {
                try {
                    val bundle = resolveMusicVideoBundle(song)
                    if (player.currentSong.value?.id == song.id && bundle != null) {
                        prewarmedVideo = bundle
                        // Pre-buffer AVPlayerItem (muted & paused) so tapping the Video button
                        // enters video mode instantly with Frame 1 already decoded.
                        val primary = bundle.candidates.firstOrNull()
                        val primaryUrl = primary?.videoUrl
                        if (primaryUrl != null && !isVideoModeActive.value) {
                            val surface = musicVideoSurfacePlayer(primaryUrl, primary.headers)
                            val pos = currentLivePositionMs()
                            val mappedPos = bundle.positionMap?.mapPosition(pos) ?: pos
                            surface.prewarmAt(mappedPos)
                        }
                    }
                    deferred.complete(bundle)
                } catch (e: CancellationException) {
                    deferred.cancel(e)
                    throw e
                } catch (e: Exception) {
                    Logger.d("IosPlaybackController", "Background MV prewarm skipped id=${song.id}: ${e::class.simpleName}")
                    deferred.complete(null)
                }
            }
    }

    private suspend fun applyResolvedMusicVideoBundle(
        song: SongItem,
        bundle: PrewarmedMusicVideo,
        requestId: Long,
    ) {
        val primary = bundle.candidates.firstOrNull()
        if (primary == null || !primary.hasDirectVideo) {
            _videoModeError.value = "NO_VIDEO"
            return
        }
        videoAudioRestoreJob?.cancel()
        videoAudioRestoreJob = null
        videoFallbackCandidates.clear()
        videoFallbackSongId = song.id
        bundle.candidates.drop(1).forEach { videoFallbackCandidates.addLast(it) }

        val needsCounterpartAudioSwitch =
            primary.musicVideoId != null &&
                player.currentPlaybackResource.value?.musicVideoId != primary.musicVideoId

        if (needsCounterpartAudioSwitch) {
            val currentAudio = player.currentPlaybackResource.value
            if (originalAudioBackup?.songId != song.id && currentAudio != null && currentAudio.musicVideoId == null) {
                originalAudioBackup = OriginalAudioBackup(song.id, currentAudio, bundle.positionMap)
            }
            var activeCandidate: PlaybackResource? = null
            val attempts = listOf(primary) + bundle.candidates.drop(1)
            for (candidate in attempts) {
                if (requestId != videoModeRequestId || player.currentSong.value?.id != song.id) return
                val switched = switchToMusicVideoAudio(song, candidate, bundle.positionMap, requestId)
                if (switched) {
                    activeCandidate = candidate
                    videoFallbackCandidates.clear()
                    val idx = attempts.indexOf(candidate)
                    attempts.drop(idx + 1).forEach { videoFallbackCandidates.addLast(it) }
                    break
                }
            }
            if (requestId != videoModeRequestId || player.currentSong.value?.id != song.id) return
            val selected = activeCandidate
            if (selected == null) {
                if (originalAudioBackup?.songId == song.id) originalAudioBackup = null
                _videoModeError.value = "NO_VIDEO"
                return
            }
            isUsingVideoAudioTrack.value = true
            videoPositionMap.value = bundle.positionMap
            videoPlaybackResource.value = selected
            failedVideoResourceIds -= (selected.musicVideoId ?: selected.videoId)
            _videoModeError.value = null
            isVideoResolving.value = false
            isVideoModeActive.value = true
            return
        }

        // Track is already a music video (or counterpart audio is already loaded).
        isUsingVideoAudioTrack.value = true
        videoPositionMap.value = bundle.positionMap
        videoPlaybackResource.value = primary
        failedVideoResourceIds -= (primary.musicVideoId ?: primary.videoId)
        _videoModeError.value = null
        isVideoResolving.value = false
        isVideoModeActive.value = true
    }

    private suspend fun switchToMusicVideoAudio(
        song: SongItem,
        candidate: PlaybackResource,
        positionMap: CounterpartPositionMap?,
        requestId: Long,
    ): Boolean {
        val switchedInBg =
            player.replacePlaybackResourceInBackground(
                song = song,
                resource = candidate,
                shouldCommit = { requestId == videoModeRequestId && player.currentSong.value?.id == song.id },
                mapPosition = { studioPos -> positionMap?.mapPosition(studioPos) ?: studioPos },
                preferResourceDuration = true,
                leadMs = 450L,
            )
        if (switchedInBg) return true
        if (requestId != videoModeRequestId || player.currentSong.value?.id != song.id) return false
        val currentStudioPos = player.currentPositionMs()
        val mappedMvPos = positionMap?.mapPosition(currentStudioPos) ?: currentStudioPos
        return player.replacePlaybackResourceAt(
            song = song,
            resource = candidate,
            positionMs = mappedMvPos,
            preferResourceDuration = true,
        )
    }

    private fun restoreOriginalAudioAfterVideoMode() {
        val backup = originalAudioBackup ?: return
        val song = player.currentSong.value?.takeIf { it.id == backup.songId } ?: run {
            originalAudioBackup = null
            return
        }
        originalAudioBackup = null
        videoAudioRestoreJob?.cancel()
        videoAudioRestoreJob =
            scope.launch {
                val restoredInBg =
                    player.replacePlaybackResourceInBackground(
                        song = song,
                        resource = backup.resource,
                        shouldCommit = { !isVideoModeActive.value && player.currentSong.value?.id == backup.songId },
                        mapPosition = { mvPos -> backup.positionMap?.reversed()?.mapPosition(mvPos) ?: mvPos },
                        preferResourceDuration = false,
                        leadMs = 450L,
                    )
                if (!restoredInBg && !isVideoModeActive.value && player.currentSong.value?.id == backup.songId) {
                    val mvPos = player.currentPositionMs()
                    val mappedStudioPos = backup.positionMap?.reversed()?.mapPosition(mvPos) ?: mvPos
                    player.replacePlaybackResourceAt(
                        song = song,
                        resource = backup.resource,
                        positionMs = mappedStudioPos,
                        preferResourceDuration = false,
                    )
                }
            }
    }

    private fun normalizeIosPlayableVideoResource(resource: PlaybackResource?): PlaybackResource? {
        if (resource == null) return null
        val mime = resource.videoMimeType.orEmpty().lowercase()
        val codecs = resource.videoCodecs.orEmpty().lowercase()
        val isUnsupportedWebm = mime.contains("webm") || codecs.contains("vp9") || codecs.contains("vp09") || codecs.contains("av01")
        val audioMime = resource.mimeType.orEmpty().lowercase()
        val hasPlayableAudio =
            resource.url.startsWith("http", ignoreCase = true) &&
                (
                    resource.url != resource.videoUrl ||
                        resource.isMuxedProgressive ||
                        audioMime.contains("mpegurl") ||
                        resource.profileId.endsWith("_PROGRESSIVE")
                )
        if (resource.hasDirectVideo && !isUnsupportedWebm && hasPlayableAudio) {
            return resource
        }
        val muxedFallbackUrl =
            resource.url.takeIf {
                it.startsWith("http", ignoreCase = true) &&
                    (
                        resource.isMuxedProgressive ||
                            audioMime.contains("mpegurl") ||
                            (audioMime.startsWith("video/mp4") && resource.profileId.endsWith("_PROGRESSIVE"))
                    )
            }
        return muxedFallbackUrl?.let { resource.copy(videoUrl = it) }
    }

    private suspend fun resolveDirectClientVideo(
        client: YouTubeClient,
        videoId: String,
        visitorData: String?,
    ): PlaybackResource? =
        runCatching {
            val response =
                GlobalYouTube.innerTube
                    .player(client, videoId, requestVisitorData = visitorData)
                    .bodyAsJsonObjectLimited(4 * 1024 * 1024)
            val playabilityStatus =
                response["playabilityStatus"]
                    ?.jsonObject
                    ?.get("status")
                    ?.jsonPrimitive
                    ?.contentOrNull
            if (playabilityStatus != null && !playabilityStatus.equals("OK", ignoreCase = true)) {
                return@runCatching null
            }
            val streamingData = response["streamingData"]?.jsonObject ?: return@runCatching null
            val durationSeconds =
                response["videoDetails"]
                    ?.jsonObject
                    ?.get("lengthSeconds")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.toLongOrNull()
            val headers = buildMap {
                put("User-Agent", client.userAgent)
                if (client.clientName.startsWith("WEB", ignoreCase = true)) {
                    put("Origin", "https://music.youtube.com")
                    put("Referer", "https://music.youtube.com/")
                }
            }

            // 1. Prefer adaptive H.264 MP4 up to 1080p paired with the MV's own adaptive AAC audio/mp4
            // (both from the exact same mvVideoId -> guaranteed 100% lip-sync & full EQ/VocalControl tap).
            var bestAdaptiveVideoUrl: String? = null
            var bestAdaptiveHeight = 0
            var bestAdaptiveWidth: Int? = null
            var bestAdaptiveAudioUrl: String? = null
            var bestAdaptiveAudioBitrate = -1
            streamingData["adaptiveFormats"]?.jsonArray?.forEach { entry ->
                val obj = entry as? JsonObject ?: return@forEach
                val fmtUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return@forEach
                val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                if (mimeType.startsWith("video/mp4")) {
                    if (mimeType.contains("av01") || mimeType.contains("vp09") || mimeType.contains("vp9")) return@forEach
                    val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
                    val width = obj["width"]?.jsonPrimitive?.intOrNull
                    if (height in (bestAdaptiveHeight + 1)..1080 || (bestAdaptiveVideoUrl == null && height > 0)) {
                        bestAdaptiveVideoUrl = fmtUrl
                        bestAdaptiveHeight = height
                        bestAdaptiveWidth = width
                    }
                } else if (mimeType.startsWith("audio/mp4")) {
                    val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: obj["averageBitrate"]?.jsonPrimitive?.intOrNull ?: 0
                    if (bestAdaptiveAudioUrl == null || bitrate > bestAdaptiveAudioBitrate) {
                        bestAdaptiveAudioUrl = fmtUrl
                        bestAdaptiveAudioBitrate = bitrate
                    }
                }
            }
            val adaptiveVideoUrl = bestAdaptiveVideoUrl
            val adaptiveAudioUrl = bestAdaptiveAudioUrl
            if (adaptiveVideoUrl != null && adaptiveAudioUrl != null) {
                return@runCatching PlaybackResource(
                    videoId = videoId,
                    url = adaptiveAudioUrl,
                    videoUrl = adaptiveVideoUrl,
                    headers = headers,
                    loudnessDb = null,
                    expiresAt = null,
                    mimeType = "audio/mp4",
                    videoMimeType = "video/mp4",
                    videoCodecs = "avc1",
                    videoWidth = bestAdaptiveWidth,
                    videoHeight = bestAdaptiveHeight.takeIf { it > 0 },
                    clientName = client.clientName,
                    profileId = "${client.clientName}_MP4_DIRECT",
                    durationSeconds = durationSeconds,
                    requireBoundedRange = false,
                )
            }

            // 2. Native Apple HLS manifest if returned (muxed MV audio + video)
            val hlsUrl = streamingData["hlsManifestUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) }
            if (hlsUrl != null) {
                return@runCatching PlaybackResource(
                    videoId = videoId,
                    url = hlsUrl,
                    videoUrl = hlsUrl,
                    headers = headers,
                    loudnessDb = null,
                    expiresAt = null,
                    mimeType = "application/x-mpegURL",
                    videoMimeType = "application/x-mpegURL",
                    clientName = client.clientName,
                    profileId = "${client.clientName}_HLS_DIRECT",
                    durationSeconds = durationSeconds,
                    requireBoundedRange = false,
                )
            }

            // 3. Muxed progressive H.264 MP4 (e.g., itag 18 / 22 — contains both MV audio & video)
            var bestProgressiveUrl: String? = null
            var bestProgressiveHeight = 0
            var bestProgressiveWidth: Int? = null
            streamingData["formats"]?.jsonArray?.forEach { entry ->
                val obj = entry as? JsonObject ?: return@forEach
                val fmtUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return@forEach
                val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
                if (!mimeType.startsWith("video/mp4")) return@forEach
                if (mimeType.contains("av01") || mimeType.contains("vp09") || mimeType.contains("vp9")) return@forEach
                val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 360
                val width = obj["width"]?.jsonPrimitive?.intOrNull
                if (height in (bestProgressiveHeight + 1)..1080 || bestProgressiveUrl == null) {
                    bestProgressiveUrl = fmtUrl
                    bestProgressiveHeight = height
                    bestProgressiveWidth = width
                }
            }
            bestProgressiveUrl?.let { progUrl ->
                PlaybackResource(
                    videoId = videoId,
                    url = progUrl,
                    videoUrl = progUrl,
                    headers = headers,
                    loudnessDb = null,
                    expiresAt = null,
                    mimeType = "video/mp4",
                    videoMimeType = "video/mp4",
                    videoCodecs = "avc1",
                    videoWidth = bestProgressiveWidth,
                    videoHeight = bestProgressiveHeight.takeIf { it > 0 },
                    clientName = client.clientName,
                    profileId = "${client.clientName}_PROGRESSIVE",
                    durationSeconds = durationSeconds,
                    requireBoundedRange = false,
                )
            }
        }.getOrNull()

    private suspend fun resolveIosVideoCandidates(videoSong: SongItem): List<PlaybackResource> {
        val candidates = mutableListOf<PlaybackResource>()
        val seenUrls = mutableSetOf<String>()
        fun addCandidate(resource: PlaybackResource?) {
            val normalized = normalizeIosPlayableVideoResource(resource) ?: return
            val videoUrl = normalized.videoUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return
            if (seenUrls.add(videoUrl)) {
                candidates += normalized
            }
        }

        val visitorData =
            GlobalYouTube.innerTube.visitorData?.takeIf { it.isNotBlank() }
                ?: runCatching { GlobalYouTube.innerTube.fetchFreshVisitorData() }.getOrNull()?.takeIf { it.isNotBlank() }

        // Tier 1: Race the fastest tokenless Apple/progressive H.264 clients IN PARALLEL
        // (VISIONOS_0_1 gives HD H.264 MP4; IOS_PRODUCER gives guaranteed tokenless itag 18 H.264 MP4;
        // ANDROID_VR_1_43_32 provides a fast HD backup) — cuts cold resolution from 3-5s to ~400ms.
        val parallelPrimaryClients =
            listOf(
                YouTubeClient.VISIONOS_0_1,
                YouTubeClient.IOS_PRODUCER,
                YouTubeClient.ANDROID_VR_1_43_32,
            )
        val primaryResults =
            coroutineScope {
                parallelPrimaryClients.map { client ->
                    async { client to resolveDirectClientVideo(client, videoSong.id, visitorData) }
                }.awaitAll()
            }
        var hasHdDirect = false
        for ((_, res) in primaryResults) {
            if (res != null) {
                addCandidate(res)
                if ((res.videoHeight ?: 0) >= 720 || res.videoMimeType.orEmpty().contains("mpegurl", ignoreCase = true)) {
                    hasHdDirect = true
                }
            }
        }
        // Only probe secondary Apple clients if the fast parallel tier found no HD direct stream.
        if (!hasHdDirect) {
            val secondaryClients =
                listOf(
                    YouTubeClient.VISIONOS,
                    YouTubeClient.IPADOS,
                    YouTubeClient.IOS,
                )
            val secondaryResults =
                coroutineScope {
                    secondaryClients.map { client ->
                        async { resolveDirectClientVideo(client, videoSong.id, visitorData) }
                    }.awaitAll()
                }
            for (res in secondaryResults) {
                if (res != null) {
                    addCandidate(res)
                    if ((res.videoHeight ?: 0) >= 720 || res.videoMimeType.orEmpty().contains("mpegurl", ignoreCase = true)) {
                        hasHdDirect = true
                    }
                }
            }
        }

        // Tier 2: Full StreamResolver (WEB_REMIX / WEB_CREATOR / TVHTML5 / IOS_PRODUCER with cipher & PoToken)
        if (!hasHdDirect) {
            val hints =
                videoSong
                    .toContentHints(wantVideo = true)
                    .withIosAudioCapabilities(
                        allowHls = true,
                        allowSabr = false,
                        allowBoundedRange = true,
                    ).withStreamCapabilities(allowProgressive = true)
            val refreshFailedResource = videoSong.id in failedVideoResourceIds
            val resolvedResource =
                runCatching {
                    if (refreshFailedResource) {
                        resolver.refresh(videoSong.id, hints, AudioQuality.MP4, videoSong)
                    } else {
                        resolver.resolve(videoSong.id, hints, AudioQuality.MP4, videoSong)
                    }
                }.getOrNull()
            val normalized = normalizeIosPlayableVideoResource(resolvedResource)
            if (normalized != null) {
                // Prefer HD StreamResolver candidate ahead of 360p progressive fallback
                val videoUrl = normalized.videoUrl
                if (videoUrl != null && seenUrls.add(videoUrl)) {
                    if ((normalized.videoHeight ?: 0) >= 720 || normalized.videoMimeType.orEmpty().contains("mpegurl", ignoreCase = true)) {
                        candidates.add(0, normalized)
                    } else {
                        candidates.add(normalized)
                    }
                }
            }
        }

        // Tier 3: Explicit IOS_PRODUCER override through StreamResolver if still empty
        if (candidates.isEmpty()) {
            val producerHints =
                videoSong
                    .toContentHints(wantVideo = true)
                    .copy(playbackClientOverrideId = "IOS_PRODUCER")
                    .withIosAudioCapabilities(
                        allowHls = false,
                        allowSabr = false,
                        allowBoundedRange = true,
                    ).withStreamCapabilities(allowProgressive = true)
            val producerResource =
                runCatching {
                    resolver.resolve(videoSong.id, producerHints, AudioQuality.MP4, videoSong)
                }.getOrNull()
            addCandidate(producerResource)
        }

        return candidates
    }

    override fun setVideoMode(wantVideo: Boolean) {
        if (deviceConnectRemote?.isActive == true) return
        videoModeRequestId++
        val requestId = videoModeRequestId
        videoModeJob?.cancel()
        val pendingSong = pendingPlayback.value?.song
        if (pendingSong != null) {
            deferredVideoModeSongId =
                pendingSong.id.takeIf { wantVideo && Settings.shared.musicVideoPlaybackEnabled && !guestLocked }
            clearVideoMode()
            return
        }
        if (!wantVideo || !Settings.shared.musicVideoPlaybackEnabled || guestLocked) {
            deferredVideoModeSongId = null
            clearVideoMode(
                preservePrewarm = !wantVideo && Settings.shared.musicVideoPlaybackEnabled && !guestLocked,
                restoreAudio = true,
            )
            return
        }
        val song = player.currentSong.value
        if (song == null || song.isLocal || song.isUploaded || song.id.startsWith("local_")) {
            deferredVideoModeSongId = null
            clearVideoMode(preservePrewarm = false)
            _videoModeError.value = "NO_VIDEO"
            return
        }
        deferredVideoModeSongId = null
        videoModeSongId = song.id
        _videoModeError.value = null

        val cached = prewarmedVideoIfFresh(song.id)
        videoFallbackCandidates.clear()
        videoFallbackSongId = song.id
        isVideoResolving.value = true
        val inFlightPrewarm = videoPrewarmDeferred?.takeIf { videoPrewarmSongId == song.id && !it.isCancelled }
        videoModeJob =
            scope.launch {
                try {
                    val bundle =
                        cached
                            ?: if (inFlightPrewarm != null) {
                                inFlightPrewarm.await() ?: resolveMusicVideoBundle(song)
                            } else {
                                resolveMusicVideoBundle(song)
                            }
                    if (requestId != videoModeRequestId || player.currentSong.value?.id != song.id) return@launch
                    if (bundle == null || bundle.candidates.firstOrNull()?.hasDirectVideo != true) {
                        failedVideoResourceIds += song.id
                        _videoModeError.value = "NO_VIDEO"
                        return@launch
                    }
                    prewarmedVideo = bundle
                    applyResolvedMusicVideoBundle(song, bundle, requestId)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Logger.w("IosPlaybackController", "Video resolution failed id=${song.id} type=${error::class.simpleName}")
                    if (requestId == videoModeRequestId) _videoModeError.value = "NO_VIDEO"
                } finally {
                    if (requestId == videoModeRequestId) isVideoResolving.value = false
                }
            }
    }

    private fun clearVideoMode(
        preservePrewarm: Boolean = false,
        restoreAudio: Boolean = false,
    ) {
        isVideoResolving.value = false
        isVideoModeActive.value = false
        isUsingVideoAudioTrack.value = false
        _videoModeError.value = null
        videoPlaybackResource.value = null
        videoPositionMap.value = null
        videoModeSongId = null
        videoFallbackCandidates.clear()
        videoFallbackSongId = null
        if (restoreAudio) {
            restoreOriginalAudioAfterVideoMode()
        } else {
            videoAudioRestoreJob?.cancel()
            videoAudioRestoreJob = null
            originalAudioBackup = null
        }
        if (!preservePrewarm) {
            videoPrewarmJob?.cancel()
            videoPrewarmJob = null
            videoPrewarmDeferred?.cancel()
            videoPrewarmDeferred = null
            videoPrewarmSongId = null
            prewarmedVideo = null
            releaseMusicVideoSurfacePlayer()
        } else {
            videoSurfacePlayer?.setForeground(false)
        }
    }

    internal fun releaseMusicVideoSurfacePlayer() {
        videoSurfacePlayer?.close()
        videoSurfacePlayer = null
        videoSurfaceUrl = null
        videoSurfaceHeaders = null
    }

    override fun reportVideoPlaybackFailure() {
        val currentSong = player.currentSong.value
        val currentSongId = currentSong?.id
        if (currentSong != null && currentSongId != null && videoFallbackSongId == currentSongId && videoFallbackCandidates.isNotEmpty()) {
            val nextCandidate = videoFallbackCandidates.removeFirst()
            Logger.w(
                "IosPlaybackController",
                "Video stream failed, switching to fallback client=${nextCandidate.clientName} profile=${nextCandidate.profileId}",
            )
            releaseMusicVideoSurfacePlayer()
            videoPlaybackResource.value = nextCandidate
            _videoModeError.value = null
            isVideoModeActive.value = true
            return
        }
        videoPlaybackResource.value?.let { res -> failedVideoResourceIds += (res.musicVideoId ?: res.videoId) }
        videoModeRequestId++
        videoModeJob?.cancel()
        clearVideoMode(preservePrewarm = false, restoreAudio = true)
        _videoModeError.value = "NO_VIDEO"
    }

    override fun seekTo(positionMs: Long) {
        if (guestLocked) return
        val external = externalControllerPlayback.value
        if (external == null && (activeSong?.isLive == true || player.currentPlaybackResource.value?.isLive == true)) return
        val target = positionMs.coerceIn(0L, external?.durationMs?.takeIf { it > 0L } ?: player.duration.value.takeIf { it > 0L } ?: Long.MAX_VALUE)
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.SEEK, positionMs = target))) return
        seekFromListenTogether(target)
        listenTogether?.sendSeek(pendingPlayback.value?.startPositionMs ?: player.currentPositionMs())
    }

    override fun setVolume(volume: Float) {
        val normalized = volume.coerceIn(0f, 1f)
        if (
            !inListenTogether &&
            interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.VOLUME, volume = normalized))
        ) {
            return
        }
        Settings.shared.volume = normalized
        player.setVolume((normalized * 100f).toInt())
    }

    internal fun seekFromListenTogether(positionMs: Long) {
        if (!canApplyListenTogetherPlayback) return
        val pending = pendingPlayback.value
        val duration = if (pending != null) pending.song.duration?.times(1000L) else player.duration.value
        val target = positionMs.coerceIn(0L, duration?.takeIf { it > 0L } ?: Long.MAX_VALUE)
        if (pending != null) {
            pendingPlayback.value = pending.copy(startPositionMs = target)
        } else {
            player.seekTo(target)
        }
        savePlaybackState()
    }

    override fun skipToNext() {
        if (guestLocked) return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.NEXT))) return
        skipToNextFromListenTogether(startPlaying = localSongChangeStartsPlayback())
    }

    internal fun skipToNextFromListenTogether(startPlaying: Boolean = pendingPlayback.value?.startPlaying ?: player.isPlaying.value) {
        if (deviceConnectRemote?.isFollowing == true || !canApplyListenTogetherPlayback) return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.NEXT, startPlaying = startPlaying))) return
        val queue = activeQueue
        val index = activeIndex + 1
        val nextSong =
            queue.getOrNull(index)
                ?: if (repeatMode.value == RepeatMode.ALL) queue.firstOrNull() else null
        val nextIndex = if (index <= queue.lastIndex) index else 0
        if (nextSong != null) {
            requestPlayback(nextSong, queue, nextIndex, startPlaying = startPlaying)
        } else if (!isFiniteQueue || canAutoLoadMore) {
            suggestedTracks.value.firstOrNull()?.let { playSuggestedTrack(it, startPlaying) }
        }
    }

    override fun skipToPrevious() {
        if (guestLocked) return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.PREVIOUS))) return
        if ((externalControllerPlayback.value?.positionMs ?: pendingPlayback.value?.startPositionMs ?: player.currentPositionMs()) > 3000L) {
            seekTo(0L)
        } else {
            skipToPreviousFromListenTogether(startPlaying = localSongChangeStartsPlayback())
        }
    }

    internal fun skipToPreviousFromListenTogether(startPlaying: Boolean = pendingPlayback.value?.startPlaying ?: player.isPlaying.value) {
        if (deviceConnectRemote?.isFollowing == true || !canApplyListenTogetherPlayback) return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.PREVIOUS, startPlaying = startPlaying))) return
        if ((pendingPlayback.value?.startPositionMs ?: player.currentPositionMs()) > 3000L) {
            seekFromListenTogether(0L)
            return
        }
        val queue = activeQueue
        val index = activeIndex - 1
        val prevSong =
            queue.getOrNull(index)
                ?: if (repeatMode.value == RepeatMode.ALL) queue.lastOrNull() else null
        val prevIndex = if (index >= 0) index else queue.lastIndex
        prevSong?.let {
            requestPlayback(it, queue, prevIndex, startPlaying = startPlaying)
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        if (inListenTogether) return
        val normalized = normalizePlaybackTempo(speed) ?: return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.SPEED, speed = normalized))) return
        Settings.shared.playbackSpeed = normalized
        player.setPlaybackSpeed(normalized)
        if (Settings.shared.varispeed) setPlaybackPitch(normalized)
    }

    override fun setPlaybackPitch(pitch: Float) {
        val normalized = normalizePlaybackTempo(pitch) ?: return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.PITCH, pitch = normalized))) return
        Settings.shared.playbackPitch = normalized
        player.setPlaybackPitch(normalized)
    }

    override fun setVocalLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        VocalControlStore.setVocalLevel(clamped)
        player.setVocalLevel(clamped)
    }

    override fun startRadio(song: SongItem) {
        if (guestLocked) return
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(
                    action = DcPlaybackAction.REPLACE_QUEUE,
                    songs = listOf(song),
                    index = 0,
                    finite = false,
                    explicitRadioQueue = true,
                    recommendationsLocked = false,
                    startPlaying = true,
                ),
            )
        ) {
            return
        }
        val current = player.currentSong.value
        if (pendingPlayback.value != null || current?.id != song.id || player.currentPlaybackResource.value == null ||
            player.loadError.value != null
        ) {
            play(song, emptyList())
            return
        }
        preResolveJob?.cancel()
        preResolveKey = null
        player.cancelCrossfadeTransition()
        clearRadioState()
        recommendationsSongsOnly = effectiveRecommendationsSongsOnly(song, explicitSongsOnly = false)
        editQueue { syncQueue(listOf(current), 0, Settings.shared.persistentShuffleAcrossQueues, Settings.shared.useLegacyShuffle) }
        bootstrapRecommendations(song.id)
    }

    override fun selectQueueChip(chipId: String) {
        if (guestLocked || deviceConnectRemote?.isFollowing == true) return
        val chip = queueChips.value.firstOrNull { it.id == chipId } ?: return
        if (chip.isSelected) return
        val seedId = currentRadioSeedId ?: state.value.currentSong?.id ?: return
        bootstrapRecommendations(
            seedSongId = seedId,
            playlistId = chip.playlistId,
            params = chip.params,
            selectedChipId = chip.id,
        )
    }

    private fun <T> editQueue(edit: MusicQueue.() -> T): T {
        val pending = pendingPlayback.value
        val result =
            if (pending == null) {
                player.editQueue(edit).also { isShuffled.value = player.isShuffleEnabled }
            } else {
                val queue = MusicQueue().apply { restore(pending.queueSnapshot) }
                queue.edit().also {
                    pendingPlayback.value = pending.copy(queueSnapshot = queue.snapshot())
                    isShuffled.value = queue.isShuffled
                }
            }
        savePlaybackState()
        return result
    }

    override fun playNext(songs: List<SongItem>) {
        if (guestLocked || songs.isEmpty()) return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.PLAY_NEXT, songs = songs))) return
        editQueue { playNext(songs, Settings.shared.preventDuplicateTracksInQueue) }
        selectIdleQueue()
    }

    override fun addToQueue(songs: List<SongItem>) {
        if (guestLocked || songs.isEmpty()) return
        if (interceptDeviceConnect(DcPlaybackCommand(DcPlaybackAction.ADD, songs = songs))) return
        editQueue { addToQueue(songs, Settings.shared.preventDuplicateTracksInQueue) }
        selectIdleQueue()
    }

    private fun selectIdleQueue() {
        if (pendingPlayback.value != null || player.currentSong.value != null) return
        val queue = player.songQueue.value
        val first = queue.firstOrNull() ?: return
        requestPlayback(first, queue, 0, startPlaying = false)
    }

    internal fun addToQueueFromListenTogether(song: SongItem) {
        if (canApplyListenTogetherPlayback) editQueue { addToQueue(listOf(song), false) }
    }

    internal fun setQueueTitleFromListenTogether(title: String?) {
        if (!canApplyListenTogetherPlayback) return
        queueTitle.value = title
        savePlaybackState()
    }

    internal fun replaceUpcomingFromListenTogether(songs: List<SongItem>) {
        if (canApplyListenTogetherPlayback) editQueue { replaceUpcomingQueue(songs) }
    }

    internal fun setPlayingFromListenTogether(playing: Boolean) {
        val pending = pendingPlayback.value
        if (pending != null) {
            if (canApplyListenTogetherPlayback) pendingPlayback.value = pending.copy(startPlaying = playing)
        } else if (playing && canApplyListenTogetherPlayback && playbackError.value == null && player.loadError.value == null) {
            player.resume()
        } else {
            player.pause()
        }
    }

    internal suspend fun playQueueFromListenTogether(
        songs: List<SongItem>,
        startIndex: Int,
        title: String?,
    ) {
        val song = songs.getOrNull(startIndex) ?: return
        requestPlayback(song, songs, startIndex, startPositionMs = 0L, startPlaying = false, preserveShuffle = false) ?: return
        val job = resolveJob
        job?.invokeOnCompletion { error ->
            if (error == null && resolveJob === job) {
                if (pendingPlayback.value != null) {
                    discardPendingPlayback()
                } else {
                    clearRadioState()
                    isFiniteQueue = true
                    queueTitle.value = title
                    savePlaybackState()
                }
            }
        }
        try {
            job?.join()
        } catch (error: CancellationException) {
            if (resolveJob === job && pendingPlayback.value != null) {
                ++requestGeneration
                job?.cancel()
                if (player.loadError.value == null) playbackError.value = null
                discardPendingPlayback()
            }
            throw error
        }
    }

    private fun discardPendingPlayback() {
        deferredVideoModeSongId = null
        pendingPlayback.value = null
        isShuffled.value = player.isShuffleEnabled
        player.cancelQueueTransition()
        player.pause()
        savePlaybackState()
    }

    private fun revokePromotedSuggestion(restoreToSuggestions: Boolean = true) {
        val promoted = promotedSuggestion ?: return
        if (!restoreToSuggestions) promoted.restoreToSuggestions = false
        val pending = pendingPlayback.value
        val queue = pending?.queueSnapshot ?: player.queueSnapshot()
        val index = queue.displayedEntryKeys?.indexOf(promoted.entryKey) ?: -1
        // Keep ownership while a fade can still be canceled back to the outgoing track.
        if (pending == null && queue.undoIdentity === promoted.queueIdentity &&
            index == queue.currentIndex + 1 && player.isCrossfadeReportingActive.value
        ) {
            return
        }
        promotedSuggestion = null
        if (guestLocked) return
        // A replaced queue, a consumed entry or the selected item is not an unused promotion.
        if (queue.undoIdentity !== promoted.queueIdentity || index <= queue.currentIndex ||
            queue.displayedItems.getOrNull(index)?.id != promoted.song.id
        ) {
            return
        }
        // The player discards preparation whose queue entry disappears; other entries keep theirs.
        editQueue { removeAt(setOf(index)) }
        if (promoted.restoreToSuggestions) {
            suggestedTracks.value = listOf(promoted.song) + suggestedTracks.value.filterNot { it.id == promoted.song.id }
        }
    }

    override fun playQueueIndex(index: Int) {
        if (guestLocked) return
        val deviceQueue = currentDeviceConnectQueue()
        val startPlaying = localSongChangeStartsPlayback()
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(DcPlaybackAction.SELECT, index = index, startPlaying = startPlaying),
                expectedQueue = deviceQueue,
            )
        ) {
            return
        }
        val queue = activeQueue
        queue.getOrNull(index)?.let { requestPlayback(it, queue, index, startPlaying = startPlaying) }
    }

    override fun playSuggestedTrack(song: SongItem) = playSuggestedTrack(song, startPlaying = localSongChangeStartsPlayback())

    private fun playSuggestedTrack(
        song: SongItem,
        startPlaying: Boolean,
    ) {
        if (guestLocked) return
        if (suggestedTracks.value.none { it.id == song.id }) return
        val expectedQueue = currentDeviceConnectQueue()
        val queue = expectedQueue.displayedItems
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(
                    action = DcPlaybackAction.REPLACE_QUEUE,
                    songs = queue + song,
                    index = queue.size,
                    title = queueTitle.value,
                    finite = isFiniteQueue,
                    explicitRadioQueue = radioExplicitFeed,
                    startPlaying = startPlaying,
                    recommendationsLocked = deviceConnectRecommendationsLocked,
                ),
                expectedQueue = expectedQueue,
            )
        ) {
            suggestedTracks.value = suggestedTracks.value.filterNot { it.id == song.id }
            return
        }
        val active = activeQueue
        suggestedTracks.value = suggestedTracks.value.filterNot { it.id == song.id }
        requestPlayback(song, active + song, active.size, startPlaying = startPlaying)
    }

    override fun removeQueueItem(index: Int) {
        removeQueueItems(setOf(index))
    }

    override fun removeQueueItems(indices: Set<Int>): QueueRemoval? {
        if (guestLocked || indices.isEmpty()) return null
        val expectedQueue = currentDeviceConnectQueue()
        val preview = MusicQueue().apply { restore(expectedQueue) }
        val removal = preview.removeAt(indices) ?: return null
        val validIndices = removal.items.mapTo(mutableSetOf()) { it.index }
        val remote = deviceConnectRemote
        val sessionId = remote?.state?.value?.sessionId
        val queueRevision = remote?.queueRevision
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(DcPlaybackAction.REMOVE, indices = validIndices),
                expectedQueue = expectedQueue,
            )
        ) {
            val after = preview.snapshot()
            val previous = deviceConnectQueueUndo
            deviceConnectQueueUndo =
                if (previous == null) {
                    DeviceConnectQueueUndo(listOf(removal), expectedQueue, after, sessionId, queueRevision?.plus(1L))
                } else {
                    previous.append(removal, expectedQueue, after, sessionId, queueRevision)
                }
            return removal
        }
        return editQueue { removeAt(validIndices) }
    }

    override fun restoreQueueItems(removals: List<QueueRemoval>) {
        if (guestLocked || removals.isEmpty()) return
        val undo = deviceConnectQueueUndo
        deviceConnectQueueUndo = null
        if (undo != null && undo.removals == removals) {
            val remote = deviceConnectRemote
            val currentQueue = currentDeviceConnectQueue()
            if (!undo.isCurrent(currentQueue, remote?.state?.value?.sessionId, remote?.queueRevision)) {
                remote?.reportError(com.metrolist.shared.deviceconnect.DcSyncError.STALE_QUEUE)
                return
            }
            if (
                remote?.intercept(
                    DcPlaybackCommand(
                        DcPlaybackAction.RESTORE_QUEUE,
                        queue = undo.before,
                        indices = undo.originalRemovalIndices(),
                    ),
                    expectedQueueRevision = undo.queueRevision,
                    expectedSessionId = undo.sessionId,
                    expectedQueue = currentQueue,
                ) == true
            ) {
                return
            }
        }
        if (deviceConnectRemote?.isFollowing == true) return
        editQueue { restore(removals) }
    }

    override fun moveQueueItem(
        from: Int,
        to: Int,
    ) {
        if (guestLocked) return
        val expectedQueue = currentDeviceConnectQueue()
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(DcPlaybackAction.MOVE, index = from, toIndex = to),
                expectedQueue = expectedQueue,
            )
        ) {
            return
        }
        editQueue { move(from, to) }
    }

    override fun reorderQueue(order: List<Int>): Boolean {
        if (guestLocked) return false
        val expectedQueue = currentDeviceConnectQueue()
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(DcPlaybackAction.REORDER, order = order),
                expectedQueue = expectedQueue,
            )
        ) {
            return true
        }
        editQueue { reorder(order) }
        return true
    }

    override fun toggleShuffle() {
        if (guestLocked) return
        val expectedQueue = currentDeviceConnectQueue()
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(DcPlaybackAction.SHUFFLE, enabled = !expectedQueue.isShuffled),
                expectedQueue = expectedQueue,
            )
        ) {
            return
        }
        editQueue { toggleShuffle(legacyShuffle = Settings.shared.useLegacyShuffle) }
    }

    override fun toggleRepeat() {
        if (guestLocked) return
        val newMode =
            when (repeatMode.value) {
                RepeatMode.OFF -> RepeatMode.ALL
                RepeatMode.ALL -> RepeatMode.ONE
                RepeatMode.ONE -> RepeatMode.OFF
            }
        if (
            interceptDeviceConnect(
                DcPlaybackCommand(DcPlaybackAction.REPEAT, repeatMode = newMode.toDeviceConnectRepeatMode()),
            )
        ) {
            return
        }
        repeatMode.value = newMode
    }

    override fun startSleepTimer(
        durationMs: Long,
        fadeOut: Boolean,
        finishCurrentSong: Boolean,
    ) {
        if (guestLocked) return
        sleepTimerController.start(durationMs, fadeOut, finishCurrentSong)
    }

    override fun stopSleepTimerAfterCurrentSong(fadeOut: Boolean) {
        if (guestLocked) return
        sleepTimerController.stopAfterCurrentSong(fadeOut)
    }

    override fun cancelSleepTimer() {
        sleepTimerController.cancel()
    }

    private fun clearRadioState() {
        radioJob?.cancel()
        radioJob = null
        currentRadioSeedId = null
        currentRadioPlaylistId = null
        currentRadioParams = null
        isFiniteQueue = false
        radioContinuation = null
        deferredRadioBootstrap = false
        queueTitle.value = null
        queueChips.value = emptyList()
        suggestedTracks.value = emptyList()
        isQueueLoading.value = false
    }

    private fun bootstrapRecommendations(
        seedSongId: String,
        playlistId: String? = null,
        params: String? = null,
        selectedChipId: String? = null,
    ) {
        if (deviceConnectRemote?.isFollowing == true || externalControllerPlayback.value != null ||
            deviceConnectRecommendationsLocked
        ) return
        radioJob?.cancel()
        preResolveJob?.cancel()
        preResolveKey = null
        revokePromotedSuggestion(restoreToSuggestions = false)
        // Classic starts with the video id alone; explicit chip choices keep their playlist.
        val requestClassic = Settings.shared.classicRecommendations
        val explicitFeed = selectedChipId != null || params != null || (playlistId != null && playlistId != "RDAMVM$seedSongId")
        radioExplicitFeed = explicitFeed
        val requestPlaylistId = playlistId ?: if (requestClassic) null else "RDAMVM$seedSongId"
        if (selectedChipId == null) {
            currentRadioSeedId = seedSongId
            currentRadioPlaylistId = requestPlaylistId
            currentRadioParams = params
            radioContinuation = null
            suggestedTracks.value = emptyList()
            deferredRadioBootstrap = isFiniteQueue && !canAutoLoadMore
            if (deferredRadioBootstrap) {
                isQueueLoading.value = false
                return
            }
        }
        radioJob =
            scope.launch {
                isQueueLoading.value = true
                try {
                    val page =
                        loadRadioRecommendations(
                            if (requestPlaylistId == null && !explicitFeed) {
                                repository().startRadioQueue(seedSongId, classic = requestClassic)
                            } else {
                                repository().startRadioQueue(
                                    videoId = seedSongId,
                                    playlistId = requestPlaylistId,
                                    params = params,
                                )
                            },
                            seedSongId,
                            isBootstrap = true,
                            requestClassic = requestClassic,
                            finiteQueue = selectedChipId == null && isFiniteQueue,
                        ) ?: return@launch
                    currentRadioSeedId = seedSongId
                    currentRadioPlaylistId = requestPlaylistId
                    currentRadioParams = params
                    if (selectedChipId != null) isFiniteQueue = false
                    deferredRadioBootstrap = false
                    revokePromotedSuggestion(restoreToSuggestions = false)
                    suggestedTracks.value = page.songs
                    recommendationHistory.remember(page.songs)
                    radioContinuation = page.continuation
                    radioContinuationClassic = requestClassic
                    val chips =
                        if (selectedChipId != null) {
                            page.chips.selectRadioQueueChip(selectedChipId)
                        } else {
                            page.chips
                        }
                    queueChips.value = chips
                    savePlaybackState()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logIosPlaybackError("Failed to load radio recommendations", e)
                    Logger.w("IosPlaybackController", "Failed to load radio recommendations type=${e::class.simpleName}")
                } finally {
                    if (currentCoroutineContext().isActive) isQueueLoading.value = false
                }
            }
    }

    private fun continueRadioIfNeeded(seedSongId: String) {
        if (!canAutoLoadMore) return
        // Continuations belong to the recommendations mode that fetched them; a
        // mode change starts a fresh radio instead of reusing the old feed.
        if (!radioExplicitFeed && radioContinuationClassic != Settings.shared.classicRecommendations) {
            radioContinuation = null
            bootstrapRecommendations(seedSongId)
            return
        }
        val continuation = radioContinuation ?: return
        if (radioJob?.isActive == true) return
        val requestClassic = Settings.shared.classicRecommendations
        radioJob =
            scope.launch {
                isQueueLoading.value = true
                try {
                    val page =
                        loadRadioRecommendations(
                            repository().continueRadioQueue(continuation),
                            seedSongId,
                            isBootstrap = false,
                            requestClassic = requestClassic,
                        )
                            ?: return@launch
                    suggestedTracks.value += page.songs
                    recommendationHistory.remember(page.songs)
                    radioContinuation = page.continuation
                    radioContinuationClassic = requestClassic
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logIosPlaybackError("Failed to continue radio queue", e)
                    Logger.w("IosPlaybackController", "Failed to continue radio queue type=${e::class.simpleName}")
                } finally {
                    if (currentCoroutineContext().isActive) isQueueLoading.value = false
                }
            }
    }

    private suspend fun loadRadioRecommendations(
        firstPage: RadioQueuePage,
        seedSongId: String,
        isBootstrap: Boolean,
        finiteQueue: Boolean = isFiniteQueue,
        requestClassic: Boolean,
    ): RadioQueuePage? =
        recommendationHistory.select(
            firstPage = firstPage,
            classic = requestClassic,
            isCurrent = {
                val allowed =
                    (radioExplicitFeed || requestClassic == Settings.shared.classicRecommendations) &&
                        (canAutoLoadMore || (isBootstrap && !finiteQueue))
                if (!allowed && isBootstrap) deferredRadioBootstrap = true
                allowed
            },
            filter = { songs ->
                val retainedSuggestions = if (isBootstrap) emptyList() else suggestedTracks.value
                val excludedIds =
                    (player.songQueue.value + activeQueue + retainedSuggestions).mapTo(mutableSetOf()) { it.id } +
                        setOfNotNull(seedSongId, player.currentSong.value?.id, pendingPlayback.value?.song?.id)
                val activeSeed =
                    pendingPlayback.value?.song
                        ?: player.currentSong.value
                        ?: activeQueue.firstOrNull { it.id == seedSongId }
                val songsOnly = effectiveRecommendationsSongsOnly(activeSeed, recommendationsSongsOnly)
                buildRadioQueueRecommendations(
                    songs,
                    excludedIds,
                    QUEUE_SOURCE_AUTO_MIX,
                    { false },
                    songsOnly = songsOnly,
                )
            },
            loadMore = { repository().continueRadioQueue(it) },
        )

    private fun newListeningSession(
        instanceId: Long,
        song: SongItem,
        playing: Boolean = false,
    ): ListeningSession {
        val origin = timeSource.markNow()
        val clock = ListeningHistoryClock { origin.elapsedNow().inWholeMilliseconds }
        clock.update(playing, Settings.shared.pauseListenHistory)
        return ListeningSession(instanceId, song, clock)
    }

    internal fun updateListeningHistoryPrivacy(paused: Boolean) {
        listeningSession?.clock?.setHistoryPaused(paused)
        crossfadeOutgoingListeningSession?.clock?.setHistoryPaused(paused)
    }

    internal fun updateListeningPlayback(
        instance: Pair<Long, SongItem>?,
        playing: Boolean,
    ) {
        if (deviceConnectRemote?.isFollowing == true || externalControllerPlayback.value != null) {
            takeListeningRecord(listeningSession)?.let(::recordListeningPlay)
            listeningSession = null
            return
        }
        val current = listeningSession
        val record = if (instance?.first != current?.instanceId) takeListeningRecord(current) else null
        if (instance?.first != current?.instanceId) {
            listeningSession = instance?.let { newListeningSession(it.first, it.second) }
        } else if (instance != null) {
            current?.song = instance.second
        }
        listeningSession?.clock?.update(playing, Settings.shared.pauseListenHistory)
        record?.let(::recordListeningPlay)
    }

    internal fun handlePlaybackOverlapEvent(event: IosPlaybackOverlapEvent) {
        when (event) {
            is IosPlaybackOverlapEvent.Started -> {
                updateListeningPlayback(event.outgoing, playing = true)
                crossfadeOutgoingListeningSession = listeningSession
                listeningSession = newListeningSession(event.incoming.first, event.incoming.second, playing = true)
                if (scrobbleManager.session()?.songId != event.outgoing.second.id) {
                    scrobbleManager.onPlayerStateChanged(isPlaying = true, song = event.outgoing.second)
                }
                crossfadeScrobbleSnapshot =
                    CrossfadeScrobbleSnapshot(
                        song = event.outgoing.second,
                        session = scrobbleManager.pauseAndGetSession(),
                        startedAt = timeSource.markNow(),
                    )
                scrobbleManager.onPlaybackInstanceStart(event.incoming.second)
            }

            is IosPlaybackOverlapEvent.Finished -> {
                takeListeningRecord(crossfadeOutgoingListeningSession)?.let(::recordListeningPlay)
                crossfadeOutgoingListeningSession = null
                crossfadeScrobbleSnapshot?.let { snapshot ->
                    snapshot.session?.let { session ->
                        val overlapMs =
                            snapshot.startedAt
                                .elapsedNow()
                                .inWholeMilliseconds
                                .coerceAtLeast(0L)
                        scrobbleManager.scrobbleSessionIfThresholdReached(
                            snapshot.song,
                            session.copy(accumulatedPlayedMs = session.accumulatedPlayedMs + overlapMs),
                        )
                    }
                }
                crossfadeScrobbleSnapshot = null
            }

            is IosPlaybackOverlapEvent.Cancelled -> {
                takeListeningRecord(listeningSession)?.let(::recordListeningPlay)
                listeningSession =
                    crossfadeOutgoingListeningSession?.apply {
                        instanceId = event.resumed.first
                        song = event.resumed.second
                    }
                if (!player.isPlaying.value) listeningSession?.let(::accumulatePlayTime)
                crossfadeOutgoingListeningSession = null
                crossfadeScrobbleSnapshot?.let { snapshot ->
                    val overlapMs =
                        snapshot.startedAt
                            .elapsedNow()
                            .inWholeMilliseconds
                            .coerceAtLeast(0L)
                    val session = snapshot.session
                    if (session != null) {
                        scrobbleManager.resumePlaybackSession(
                            snapshot.song,
                            session.copy(accumulatedPlayedMs = session.accumulatedPlayedMs + overlapMs),
                            playing = player.isPlaying.value,
                        )
                    } else {
                        scrobbleManager.onPlayerStateChanged(isPlaying = player.isPlaying.value, song = event.resumed.second)
                    }
                }
                crossfadeScrobbleSnapshot = null
            }
        }
    }

    private fun accumulatePlayTime(session: ListeningSession) {
        session.clock.update(playing = false, historyPaused = Settings.shared.pauseListenHistory)
    }

    private fun takeListeningRecord(session: ListeningSession?): Pair<SongItem, Long>? {
        session ?: return null
        accumulatePlayTime(session)
        return (session.song to session.clock.elapsedMs()).also { session.clock.reset() }
    }

    private fun recordListeningPlay(record: Pair<SongItem, Long>) {
        scope.launch { recordQualifiedPlay(record) }
    }

    private suspend fun recordQualifiedPlay(record: Pair<SongItem, Long>?) {
        val (song, playTimeMs) = record ?: return
        if (!isQualifiedLocalPlay(playTimeMs, Settings.shared.historyDuration, Settings.shared.pauseListenHistory)) return
        try {
            database.withDatabaseTransaction {
                val dao = database.dao()
                dao.upsertHistorySong(song)
                dao.incrementTotalPlayTime(song.id, playTimeMs)
                dao.insert(
                    Event(
                        songId = song.id,
                        timestamp = Clock.System.now().toLocalDateTime(TimeZone.UTC),
                        playTime = playTimeMs,
                        source = "LOCAL",
                    ),
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logIosPlaybackError("Failed to record local play for ${song.id}", error)
            Logger.w("IosPlaybackController", "Failed to record local play id=${song.id}")
        }
        if (Settings.shared.useLocalHomeRecommendations) recordRelatedSongs(song.id)
    }

    /** Stores the songs YouTube relates to [songId] for history-based Quick picks. */
    private suspend fun recordRelatedSongs(songId: String) {
        // Local files have no YouTube watch id, so their relations cannot be fetched.
        if (songId.startsWith("local_")) return
        try {
            val dao = database.dao()
            if (dao.hasRelatedSongs(songId)) return
            val related =
                repository()
                    .startRadio(songId)
                    .filter { it.id.isNotBlank() && it.id != songId && !it.isNonMusicalVideo && !it.isPodcast }
                    .distinctBy { it.id }
                    .take(RELATED_SONGS_LIMIT)
            if (related.isEmpty()) return
            database.withDatabaseTransaction {
                // Recheck inside the transaction: overlapping qualified plays of the
                // same seed could both pass the check above before either write.
                if (dao.hasRelatedSongs(songId)) return@withDatabaseTransaction
                related.forEach { relatedSong ->
                    dao.upsertHistorySong(relatedSong)
                    dao.insert(RelatedSongMap(songId = songId, relatedSongId = relatedSong.id))
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logIosPlaybackError("Failed to record related songs for $songId", error)
            Logger.w("IosPlaybackController", "Failed to record related songs id=$songId")
        }
    }

    private fun requestPlayback(
        requestedSong: SongItem,
        queue: List<SongItem>,
        index: Int,
        startPositionMs: Long? = null,
        startPlaying: Boolean = true,
        preserveShuffle: Boolean = true,
        shuffle: Boolean = false,
        queueSnapshotOverride: MusicQueueSnapshot? = null,
    ): SongItem? {
        val pendingQueue =
            if (queueSnapshotOverride != null) {
                MusicQueue().apply { restore(queueSnapshotOverride) }
            } else {
                MusicQueue().apply {
                    restore(pendingPlayback.value?.queueSnapshot ?: player.queueSnapshot())
                    val songs = queue.ifEmpty { listOf(requestedSong) }
                    if (shuffle) {
                        setQueue(songs, index)
                        toggleShuffle(preserveHistory = false, legacyShuffle = Settings.shared.useLegacyShuffle)
                    } else if (preserveShuffle) {
                        syncQueue(songs, index, Settings.shared.persistentShuffleAcrossQueues, Settings.shared.useLegacyShuffle)
                    } else {
                        setQueue(songs, index)
                    }
                }
            }
        val song = pendingQueue.currentItem() ?: return null
        audioRecovery.select(song.id)
        if (song.id != player.currentSong.value?.id && deferredVideoModeSongId != song.id) {
            deferredVideoModeSongId = null
            videoModeRequestId++
            videoModeJob?.cancel()
            clearVideoMode()
        }
        Settings.shared.pendingContinuePlayback = false
        queuedContinuePlayback?.cancel()
        queuedContinuePlayback = null
        resolveJob?.cancel()
        audioQualityReloadJob?.cancel()
        preResolveJob?.cancel()
        preResolveKey = null
        val generation = ++requestGeneration
        val initialPosition = startPositionMs ?: 0L
        val podcastWrite = flushPodcastProgress()
        val previousSong = player.currentSong.value
        val failedResource = player.currentPlaybackResource.value.takeIf { player.loadError.value != null }
        val failedCaptureResource = player.audioCaptureFailure?.resource
        val refreshExpiredUrl =
            failedResource === failedCaptureResource && player.audioCaptureFailure?.category == PlaybackFailureCategory.URL_EXPIRED
        player.suspendForQueueTransition(song.id)
        pendingPlayback.value =
            PendingPlayback(generation, song, pendingQueue.snapshot(), initialPosition, startPlaying = startPlaying)
        isShuffled.value = pendingQueue.isShuffled
        playbackError.value = null
        resolveJob =
            scope.launch {
                var bgTaskId: UIBackgroundTaskIdentifier = UIBackgroundTaskInvalid
                try {
                    bgTaskId =
                        UIApplication.sharedApplication.beginBackgroundTaskWithName("MetrolistPlaybackResolution") {
                            if (bgTaskId != UIBackgroundTaskInvalid) {
                                UIApplication.sharedApplication.endBackgroundTask(bgTaskId)
                                bgTaskId = UIBackgroundTaskInvalid
                            }
                        }
                    podcastWrite?.join()
                    val resumePosition = PodcastLibrary.resumePosition(database, song, startPositionMs ?: 0L.takeIf { guestLocked })
                    currentCoroutineContext().ensureActive()
                    if (generation != requestGeneration) return@launch
                    pendingPlayback.value =
                        pendingPlayback.value?.let { pending ->
                            if (pending.startPositionMs == initialPosition) {
                                pending.copy(startPositionMs = resumePosition)
                            } else {
                                pending
                            }
                        }
                    val failedCachedVideoId = failedResource?.takeIf { it.clientName == "local" }?.videoId
                    if (failedCachedVideoId != null) {
                        try {
                            audioStorage?.invalidateCachedAudio(failedCachedVideoId, requireNotNull(failedResource).url)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            logIosPlaybackError("Cached audio invalidation failed for ${song.id}", error)
                            Logger.w(
                                "IosPlaybackController",
                                "Cached audio invalidation failed id=${song.id} type=${error::class.simpleName}",
                            )
                        }
                    } else {
                        failedResource
                            ?.takeUnless {
                                it === failedCaptureResource && player.audioCaptureFailure?.shouldExcludeProfile != true
                            }?.let { failed ->
                                resolver.reportPlaybackFailure(
                                    videoId = failed.videoId,
                                    clientName = failed.clientName,
                                    responseCode =
                                        player.audioCaptureFailure
                                            ?.takeIf { it.resource === failed }
                                            ?.cause
                                            ?.findPlaybackHttpStatusCode(),
                                    profileId = failed.profileId,
                                    hints =
                                        (previousSong?.toContentHints(wantVideo = false) ?: ContentHints())
                                            .withIosAudioCapabilities(allowHls = !failed.isDirectFile && !failed.isSabr),
                                    category =
                                        player.audioCaptureFailure?.takeIf { it.resource === failed }?.category
                                            ?: PlaybackFailureCategory.UNKNOWN,
                                )
                            }
                    }
                    var resource = resolveAudioResource(song, skipCachedAudio = failedCachedVideoId == song.id, refresh = refreshExpiredUrl)
                    currentCoroutineContext().ensureActive()
                    if (generation != requestGeneration) return@launch
                    if (song.isPodcast && song.duration == null && pendingPlayback.value?.startPositionMs == resumePosition &&
                        startPositionMs == null && !guestLocked
                    ) {
                        val position =
                            PodcastLibrary.resumePosition(
                                database,
                                song,
                                durationMs =
                                    resource.durationSeconds?.times(1000L) ?: 0L,
                            )
                        currentCoroutineContext().ensureActive()
                        if (generation != requestGeneration) return@launch
                        pendingPlayback.value = pendingPlayback.value?.copy(startPositionMs = position)
                    }
                    var pending = pendingPlayback.value?.takeIf { it.generation == generation } ?: return@launch
                    player.play(song, resource, startPlaying = pending.startPlaying, startPositionMs = pending.startPositionMs)
                    while (player.loadError.value != null) {
                        val failure = player.audioCaptureFailure?.takeIf { it.resource === resource } ?: break
                        if (!audioRecovery.retry(failure)) break
                        if (failure.shouldExcludeProfile) reportAudioCaptureFailure(failure)
                        resource =
                            resolveAudioResource(
                                song,
                                skipCachedAudio = true,
                                refresh = failure.category == PlaybackFailureCategory.URL_EXPIRED,
                            )
                        currentCoroutineContext().ensureActive()
                        if (generation != requestGeneration) return@launch
                        pending = pendingPlayback.value?.takeIf { it.generation == generation } ?: return@launch
                        player.play(song, resource, startPlaying = pending.startPlaying, startPositionMs = pending.startPositionMs)
                    }
                    check(player.loadError.value == null) { "iOS player rejected playback resource" }
                    player.editQueue { restore(pending.queueSnapshot) }
                    pendingPlayback.value = null
                    if (deferredVideoModeSongId == song.id) {
                        deferredVideoModeSongId = null
                        setVideoMode(true)
                    }
                    if (previousSong?.id == song.id) scrobbleManager.onPlaybackInstanceStart(song)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (generation != requestGeneration) return@launch
                    if (deferredVideoModeSongId == song.id) deferredVideoModeSongId = null
                    logIosPlaybackError("Playback resolution failed for ${song.id}", error)
                    handleTerminalPlaybackFailure(
                        pendingPlayback.value?.startPlaying == true,
                        player.audioCaptureFailure?.category
                            ?: if (player.loadError.value !=
                                null
                            ) {
                                player.failedPlaybackCategory
                            } else {
                                PlaybackFailureClassifier.fromThrowable(error)
                            },
                    )
                    previousSong?.let { previous ->
                        val currentQueue = player.songQueue.value
                        val previousIndex =
                            currentQueue.indexOfFirst { it === previous }.takeIf { it >= 0 }
                                ?: currentQueue.indexOf(previous)
                        if (previousIndex >= 0) player.syncQueue(currentQueue, previousIndex)
                    }
                    Logger.w("IosPlaybackController", "Playback resolution failed id=${song.id} type=${error::class.simpleName}")
                } finally {
                    if (bgTaskId != UIBackgroundTaskInvalid) {
                        UIApplication.sharedApplication.endBackgroundTask(bgTaskId)
                        bgTaskId = UIBackgroundTaskInvalid
                    }
                }
            }
        return song
    }

    private suspend fun cachePlaybackAudio(
        song: SongItem,
        resource: PlaybackResource,
    ) {
        if (!resource.url.startsWith("https://", ignoreCase = true)) return
        try {
            val storage = audioStorage ?: return
            storage.cacheSong(song, resource)
            if (Settings.shared.skipSilence) {
                storage.getCachedPlaybackResource(song, allowOpusRemux = iosOpusRemuxSupported)?.let {
                    player.analyzeSilenceFromCache(song, it)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logIosPlaybackError("Audio cache failed for ${song.id}", error)
            Logger.w("IosPlaybackController", "Audio cache failed id=${song.id} type=${error::class.simpleName}")
        }
    }

    private suspend fun reportAudioCaptureFailure(failure: IosAudioCaptureFailure) {
        if (!failure.shouldExcludeProfile) return
        val resource = failure.resource
        val song = player.songQueue.value.firstOrNull { it.id == resource.videoId }
        resolver.reportPlaybackFailure(
            resource.videoId,
            resource.clientName,
            failure.cause?.findPlaybackHttpStatusCode(),
            resource.profileId,
            hints = (song?.toContentHints(wantVideo = false) ?: ContentHints()).withIosAudioCapabilities(),
            category = failure.category,
        )
    }

    private suspend fun resolveAudioResource(
        song: SongItem,
        skipCachedAudio: Boolean = false,
        refresh: Boolean = false,
    ): PlaybackResource {
        val excludedProfiles = audioRecovery.excludedProfiles(song.id)
        if (!skipCachedAudio && !refresh && excludedProfiles.isEmpty()) {
            try {
                audioStorage?.getCachedPlaybackResource(song, allowOpusRemux = iosOpusRemuxSupported)?.let { return it }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logIosPlaybackError("Cached audio lookup failed for ${song.id}", error)
                Logger.w("IosPlaybackController", "Cached audio lookup failed id=${song.id} type=${error::class.simpleName}")
            }
        }
        val quality = iosPlaybackAudioQuality(Settings.shared.audioQuality)
        return resolveIosAudioResource(
            quality,
            refresh = refresh,
            forceAac = audioRecovery.forceAac(song.id),
            allowOpusRemux = iosOpusRemuxSupported,
        ) { requestedQuality, isRefresh, allowHls ->
            val hints =
                song.toContentHints(wantVideo = false).withIosAudioCapabilities(allowHls)
            if (excludedProfiles.isEmpty() && !isRefresh) {
                resolver.resolve(song.id, hints, requestedQuality, song)
            } else {
                resolver.resolveRemote(
                    song.id,
                    if (excludedProfiles.isEmpty()) hints else hints.copy(playbackClientOverrideId = null),
                    requestedQuality,
                    song,
                    refresh = true,
                    excludedProfiles = excludedProfiles,
                )
            }
        }
    }

    private fun updatePodcastProgress() {
        if (pendingPlayback.value != null || player.playbackInstance.value == null) return
        podcastProgress.update(player.currentSong.value, player.currentPositionMs(), player.duration.value, player.isPlaying.value)
    }

    private fun flushPodcastProgress(): Job? {
        updatePodcastProgress()
        return podcastProgress.flush()
    }

    private fun savePlaybackState(): CompletableDeferred<Unit> {
        flushPodcastProgress()
        if (!Settings.shared.persistentQueue) {
            return submitCheckpoint(null)
        }
        val pending = pendingPlayback.value
        val queue = queueForPersistence(pending?.queueSnapshot ?: player.queueSnapshot())
        if (queue.displayedItems.isEmpty()) {
            return submitCheckpoint(null)
        }
        val state =
            QueuePlaybackState(
                queue =
                    queue.copy(
                        currentIndex = queue.currentIndex.coerceIn(queue.displayedItems.indices),
                        recommendationsSongsOnly = recommendationsSongsOnly,
                    ),
                positionMs = pending?.startPositionMs ?: player.currentPositionMs(),
                repeatMode = repeatMode.value,
                queueTitle = queueTitle.value,
                radioSeedSongId = currentRadioSeedId,
                radioPlaylistId = currentRadioPlaylistId,
                radioParams = currentRadioParams,
                radioQueueFinite = isFiniteQueue,
                wasPlaying = pending?.startPlaying ?: (player.isPlaying.value || Settings.shared.pendingContinuePlayback),
            )
        return submitCheckpoint(state)
    }

    private fun queueForPersistence(queue: MusicQueueSnapshot): MusicQueueSnapshot {
        val promoted = promotedSuggestion ?: return queue
        if (queue.undoIdentity == null || queue.undoIdentity !== promoted.queueIdentity ||
            player.playbackInstance.value?.first != promoted.playbackInstanceId || player.isCrossfadeReportingActive.value
        ) {
            return queue
        }
        val keys = queue.displayedEntryKeys ?: return queue
        val index = keys.indexOf(promoted.entryKey)
        if (keys.size != queue.displayedItems.size || queue.currentIndex !in queue.displayedItems.indices ||
            index <= queue.currentIndex || queue.displayedItems.getOrNull(index)?.id != promoted.song.id
        ) {
            return queue
        }
        val originalIndices = queue.originalIndices
        if (originalIndices.size != queue.displayedItems.size || queue.originalItems.size != queue.displayedItems.size ||
            originalIndices.toSet().size != queue.originalItems.size ||
            originalIndices.indices.any { queue.originalItems.getOrNull(originalIndices[it]) != queue.displayedItems[it] }
        ) {
            return queue
        }
        val originalIndex = originalIndices[index]
        // Checkpoints omit only the unused owned occurrence, leaving the live queue and explicit duplicates intact.
        return queue
            .copy(
                displayedItems = queue.displayedItems.filterIndexed { entryIndex, _ -> entryIndex != index },
                originalItems = queue.originalItems.filterIndexed { entryIndex, _ -> entryIndex != originalIndex },
                originalIndices =
                    originalIndices.filterIndexed { entryIndex, _ -> entryIndex != index }.map {
                        if (it > originalIndex) it - 1 else it
                    },
            ).also {
                it.undoIdentity = queue.undoIdentity
                it.displayedEntryKeys = keys.filterIndexed { entryIndex, _ -> entryIndex != index }
            }
    }

    private fun restorePersistedPlayback() {
        Settings.shared.pendingContinuePlayback = false
        if (!Settings.shared.persistentQueue) return
        val raw = Settings.shared.persistentPlaybackState
        if (raw.isBlank()) return
        try {
            val jsonElement = persistenceJson.parseToJsonElement(raw).jsonObject
            var queueSnapshot: MusicQueueSnapshot
            var posMs: Long
            var repMode: RepeatMode
            val qTitle: String? = jsonElement["queueTitle"]?.jsonPrimitive?.contentOrNull
            val radioSeed: String? =
                (jsonElement["radioSeedSongId"] ?: jsonElement["radioQueueSeedSongId"])?.jsonPrimitive?.contentOrNull
            val radioPlaylist: String? =
                (jsonElement["radioPlaylistId"] ?: jsonElement["radioQueuePlaylistId"])?.jsonPrimitive?.contentOrNull
            val radioParams: String? =
                (jsonElement["radioParams"] ?: jsonElement["radioQueueParams"])?.jsonPrimitive?.contentOrNull

            when {
                jsonElement.containsKey("queue") && jsonElement["queue"] is JsonArray -> {
                    val songs =
                        persistenceJson.decodeFromJsonElement(
                            ListSerializer(SongItem.serializer()),
                            jsonElement.getValue("queue"),
                        )
                    val currentIndex = jsonElement["currentIndex"]?.jsonPrimitive?.intOrNull ?: 0
                    posMs = jsonElement["positionMs"]?.jsonPrimitive?.longOrNull ?: 0L
                    repMode =
                        jsonElement["repeatMode"]?.jsonPrimitive?.contentOrNull?.let { name ->
                            runCatching { RepeatMode.valueOf(name) }.getOrNull()
                        } ?: RepeatMode.OFF
                    queueSnapshot =
                        MusicQueueSnapshot(
                            songs,
                            songs,
                            currentIndex,
                            isShuffled = jsonElement["isShuffled"]?.jsonPrimitive?.booleanOrNull ?: false,
                        )
                }

                jsonElement.containsKey("queueSongs") -> {
                    val songs =
                        persistenceJson.decodeFromJsonElement(
                            ListSerializer(SongItem.serializer()),
                            jsonElement.getValue("queueSongs"),
                        )
                    val currentIndex = jsonElement["currentMediaItemIndex"]?.jsonPrimitive?.intOrNull ?: 0
                    posMs = jsonElement["currentPosition"]?.jsonPrimitive?.longOrNull ?: 0L
                    val repeatInt = jsonElement["repeatMode"]?.jsonPrimitive?.intOrNull ?: 0
                    repMode =
                        when (repeatInt) {
                            1 -> RepeatMode.ONE
                            2 -> RepeatMode.ALL
                            else -> RepeatMode.OFF
                        }
                    queueSnapshot =
                        MusicQueueSnapshot(
                            songs,
                            songs,
                            currentIndex,
                            isShuffled = jsonElement["shuffleModeEnabled"]?.jsonPrimitive?.booleanOrNull ?: false,
                        )
                }

                jsonElement.containsKey("queue") && jsonElement["queue"] is JsonObject -> {
                    queueSnapshot = persistenceJson.decodeFromJsonElement(StoredQueueSnapshotSerializer, jsonElement.getValue("queue"))
                    posMs = jsonElement["positionMs"]?.jsonPrimitive?.longOrNull ?: 0L
                    repMode =
                        jsonElement["repeatMode"]?.jsonPrimitive?.contentOrNull?.let { name ->
                            runCatching { RepeatMode.valueOf(name) }.getOrNull()
                        } ?: RepeatMode.OFF
                }

                else -> {
                    return
                }
            }

            val revision = jsonElement["revision"]?.jsonPrimitive?.contentOrNull
            var wasPlaying =
                jsonElement["wasPlaying"]?.jsonPrimitive?.booleanOrNull
                    ?: jsonElement["playWhenReady"]?.jsonPrimitive?.booleanOrNull
                    ?: false
            val rawCheckpoint = Settings.shared.persistentPlaybackPosition
            val checkpoint =
                runCatching {
                    persistenceJson.decodeFromString(QueuePositionCheckpoint.serializer(), rawCheckpoint)
                }.getOrNull()?.takeIf { it.revision == revision && it.currentIndex in queueSnapshot.displayedItems.indices }
            if (checkpoint != null) {
                queueSnapshot = queueSnapshot.copy(currentIndex = checkpoint.currentIndex)
                posMs = checkpoint.positionMs
                repMode = checkpoint.repeatMode
                wasPlaying = checkpoint.wasPlaying
            } else if (rawCheckpoint.isNotBlank()) {
                runCatching { persistenceJson.parseToJsonElement(rawCheckpoint).jsonObject }.getOrNull()?.let { androidCheckpoint ->
                    val checkpointRevision = androidCheckpoint["revision"]?.jsonPrimitive?.contentOrNull
                    val checkpointIndex = androidCheckpoint["currentIndex"]?.jsonPrimitive?.intOrNull
                    if (
                        checkpointRevision != null &&
                        checkpointRevision == revision &&
                        checkpointIndex != null &&
                        checkpointIndex in queueSnapshot.displayedItems.indices
                    ) {
                        queueSnapshot = queueSnapshot.copy(currentIndex = checkpointIndex)
                        androidCheckpoint["positionMs"]?.jsonPrimitive?.longOrNull?.let { posMs = it }
                        androidCheckpoint["repeatMode"]?.jsonPrimitive?.intOrNull?.let { repeatInt ->
                            repMode =
                                when (repeatInt) {
                                    1 -> RepeatMode.ONE
                                    2 -> RepeatMode.ALL
                                    else -> RepeatMode.OFF
                                }
                        }
                        androidCheckpoint["playWhenReady"]?.jsonPrimitive?.booleanOrNull?.let { wasPlaying = it }
                    }
                }
            }
            if (queueSnapshot.displayedItems.isEmpty() || queueSnapshot.currentIndex !in queueSnapshot.displayedItems.indices) return
            recommendationsSongsOnly = queueSnapshot.recommendationsSongsOnly
            currentRadioSeedId = radioSeed
            currentRadioPlaylistId = radioPlaylist
            this.currentRadioParams = radioParams
            isFiniteQueue = jsonElement["radioQueueFinite"]?.jsonPrimitive?.booleanOrNull ?: (queueSnapshot.displayedItems.size > 1)
            queueTitle.value = qTitle
            val rememberModes = Settings.shared.rememberShuffleAndRepeat
            repeatMode.value = if (rememberModes) repMode else RepeatMode.OFF
            player.restoreQueue(queueSnapshot.forRestore(rememberModes))
            isShuffled.value = player.isShuffleEnabled
            if (posMs > 0L) {
                player.seekTo(posMs)
            }
            val resumeMode = Settings.shared.resumeOnOpenMode
            Settings.shared.pendingContinuePlayback = resumeMode == ResumeOnOpenMode.ASK && wasPlaying
            if (resumeMode == ResumeOnOpenMode.CONTINUE && wasPlaying) {
                queuedContinuePlayback =
                    scope.launch {
                        queuedContinuePlayback = null
                        togglePlayPause()
                    }
            }
            if (radioSeed != null) {
                bootstrapRecommendations(
                    seedSongId = radioSeed,
                    playlistId = radioPlaylist,
                    params = radioParams,
                )
            }
        } catch (e: Exception) {
            logIosPlaybackError("Failed to restore persisted playback", e)
            Logger.w("IosPlaybackController", "Failed to restore persisted playback type=${e::class.simpleName}")
        }
    }
}

private fun DcRepeatMode.toIosRepeatMode(): RepeatMode =
    when (this) {
        DcRepeatMode.OFF -> RepeatMode.OFF
        DcRepeatMode.ALL -> RepeatMode.ALL
        DcRepeatMode.ONE -> RepeatMode.ONE
    }

private fun RepeatMode.toDeviceConnectRepeatMode(): DcRepeatMode =
    when (this) {
        RepeatMode.OFF -> DcRepeatMode.OFF
        RepeatMode.ALL -> DcRepeatMode.ALL
        RepeatMode.ONE -> DcRepeatMode.ONE
    }

private fun logIosPlaybackError(
    message: String,
    error: Throwable,
) {
    PlaybackEventLog.error(PlaybackEventKind.OTHER, "IosPlaybackController", message, error)
}
