package com.hikinggear.platform

import com.hikinggear.geo.ActiveHikeSession
import com.hikinggear.geo.LiveLocation
import com.hikinggear.geo.RecordingStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LocationSample(
    val location: LiveLocation,
    val epochMs: Long,
)

/**
 * Coordinates live hike recording directly from native location callbacks so
 * points continue accumulating even when Compose UI recomposition is paused.
 */
object HikeRecordingManager {
    private const val MAX_INITIAL_FIX_AGE_MS = 15_000L

    private val _session = MutableStateFlow<ActiveHikeSession?>(null)
    val session: StateFlow<ActiveHikeSession?> = _session.asStateFlow()

    private val _liveLocation = MutableStateFlow<LiveLocation?>(null)
    val liveLocation: StateFlow<LiveLocation?> = _liveLocation.asStateFlow()

    private var hydrated = false
    private var lastLiveSample: LocationSample? = null

    fun ensureHydrated(): ActiveHikeSession? = ensureHydrated(syncController = true)

    fun ensureHydrated(syncController: Boolean): ActiveHikeSession? {
        if (!hydrated) {
            hydrated = true
            _session.value = LocalFileStore.readActiveSession()?.let(ActiveHikeSession::deserialize)
        }
        if (syncController && _session.value?.status == RecordingStatus.RECORDING) {
            BackgroundLocationController.setRecordingActive(true)
        }
        return _session.value
    }

    fun start(
        sourceFileId: String? = null,
        nowMs: Long = currentTimeMillis(),
    ): ActiveHikeSession {
        ensureHydrated(syncController = false)
        _session.value?.let { return it }

        val started = ActiveHikeSession.start(nowMs, sourceFileId = sourceFileId)
        val initial = seedFromRecentFix(started, nowMs)
        _session.value = initial
        LocalFileStore.writeActiveSession(initial.serialize())
        BackgroundLocationController.setRecordingActive(true)
        return initial
    }

    fun pause(nowMs: Long = currentTimeMillis()): ActiveHikeSession? {
        ensureHydrated(syncController = false)
        val current = _session.value ?: return null
        val paused = current.pause(nowMs)
        _session.value = paused
        LocalFileStore.writeActiveSession(paused.serialize())
        BackgroundLocationController.setRecordingActive(false)
        return paused
    }

    fun resume(nowMs: Long = currentTimeMillis()): ActiveHikeSession? {
        ensureHydrated(syncController = false)
        val current = _session.value ?: return null
        val resumed = current.resume(nowMs)
        val updated = seedFromRecentFix(resumed, nowMs)
        _session.value = updated
        LocalFileStore.writeActiveSession(updated.serialize())
        BackgroundLocationController.setRecordingActive(true)
        return updated
    }

    fun clear() {
        hydrated = true
        _session.value = null
        LocalFileStore.clearActiveSession()
        BackgroundLocationController.setRecordingActive(false)
    }

    fun updateLiveLocation(
        location: LiveLocation?,
        epochMs: Long = currentTimeMillis(),
    ) {
        _liveLocation.value = location
        lastLiveSample = location?.let { LocationSample(it, epochMs) }
    }

    fun onLocationSamples(samples: List<LocationSample>) {
        if (samples.isEmpty()) return
        val latest = samples.last()
        _liveLocation.value = latest.location
        lastLiveSample = latest

        if (!hydrated) {
            ensureHydrated(syncController = false)
        }
        val current = _session.value ?: return
        if (current.status != RecordingStatus.RECORDING) return

        var updated = current
        var changed = false
        for (sample in samples) {
            val next = updated.appendLocation(sample.location, sample.epochMs)
            if (next != null) {
                updated = next
                changed = true
            }
        }
        if (changed) {
            _session.value = updated
            LocalFileStore.writeActiveSession(updated.serialize())
        }
    }

    fun onLocationSample(location: LiveLocation, epochMs: Long) {
        onLocationSamples(listOf(LocationSample(location, epochMs)))
    }

    internal fun resetForTest() {
        hydrated = false
        lastLiveSample = null
        _session.value = null
        _liveLocation.value = null
        BackgroundLocationController.setRecordingActive(false)
    }

    private fun seedFromRecentFix(session: ActiveHikeSession, nowMs: Long): ActiveHikeSession {
        val sample = lastLiveSample ?: return session
        if ((nowMs - sample.epochMs) !in 0L..MAX_INITIAL_FIX_AGE_MS) return session
        return session.appendLocation(sample.location, nowMs) ?: session
    }
}
