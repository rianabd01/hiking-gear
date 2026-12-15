package com.hikinggear

import com.hikinggear.geo.ActiveHikeSession
import com.hikinggear.geo.GpxParser
import com.hikinggear.geo.LatLon
import com.hikinggear.geo.LiveLocation
import com.hikinggear.geo.RecordingStatus
import com.hikinggear.geo.formatDurationHms
import com.hikinggear.platform.HikeRecordingManager
import com.hikinggear.platform.LocalFileStore
import com.hikinggear.platform.LocationSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HikeRecorderTest {
    @Test
    fun startPauseResumePersistAndExportGpxRoundTrip() {
        val t0 = 1_763_812_800_000L // 2025-11-22T12:00:00Z
        var session = ActiveHikeSession.start(t0, sourceFileId = "gpx__Gunung Lawu.gpx")

        // Append two valid points (>5m apart) and one jitter point (<5m, should be ignored)
        session = session.appendLocation(LiveLocation(LatLon(-7.6250, 111.1920), 2100.0, 8.0), t0 + 10_000)!!
        assertNull(session.appendLocation(LiveLocation(LatLon(-7.62501, 111.19201), 2100.5, 8.0), t0 + 15_000))
        session = session.appendLocation(LiveLocation(LatLon(-7.6260, 111.1920), 2150.0, 10.0), t0 + 60_000)!!

        // Pause after 60s -> GPS points ignored while paused, elapsed time stops growing
        session = session.pause(t0 + 60_000)
        assertEquals(RecordingStatus.PAUSED, session.status)
        assertNull(session.appendLocation(LiveLocation(LatLon(-7.6270, 111.1920), 2200.0, 8.0), t0 + 120_000))
        assertEquals(60_000L, session.elapsedMs(t0 + 300_000))

        // Simulate app close & reopen via LocalFileStore persistence
        assertTrue(LocalFileStore.writeActiveSession(session.serialize()))
        val restoredRaw = LocalFileStore.readActiveSession()
        assertNotNull(restoredRaw)
        val restored = ActiveHikeSession.deserialize(restoredRaw)
        assertNotNull(restored)
        assertEquals(RecordingStatus.PAUSED, restored.status)
        assertEquals(2, restored.pointCount)
        assertEquals("gpx__Gunung Lawu.gpx", restored.sourceFileId)
        assertTrue(LocalFileStore.clearActiveSession())

        // Resume creates a new track segment so pause gap doesn't teleport
        val resumed = restored.resume(t0 + 300_000)
            .appendLocation(LiveLocation(LatLon(-7.6280, 111.1930), 2220.0, 8.0), t0 + 330_000)!!
            .appendLocation(LiveLocation(LatLon(-7.6290, 111.1930), 2260.0, 8.0), t0 + 360_000)!!

        assertEquals(120_000L, resumed.elapsedMs(t0 + 360_000))
        assertEquals("00:02:00", formatDurationHms(resumed.elapsedMs(t0 + 360_000)))

        // Export GPX and parse back with GpxParser
        val gpxXml = resumed.toGpxXml("Test Lawu", "Jalur Cemoro Sewu & kabut")
        val parsed = GpxParser.parse(gpxXml)
        assertEquals("Test Lawu", parsed.name)
        assertEquals("Jalur Cemoro Sewu & kabut", parsed.description)
        assertEquals(350_000L, parsed.durationMs)
        assertEquals(2, parsed.tracks.size)
        assertEquals(4, parsed.tracks.sumOf { it.points.size })
        assertTrue(parsed.totalDistanceMeters > 200.0)
        assertNotNull(parsed.bounds)
    }

    @Test
    fun appendLocationFiltersInvalidAndStaleFixesWhileAllowingCanopyAccuracy() {
        val t0 = 1_763_812_800_000L
        var session = ActiveHikeSession.start(t0)

        // Reject NaN, negative accuracy, >80m accuracy, and pre-start stale fixes
        assertNull(session.appendLocation(LiveLocation(LatLon(Double.NaN, 111.0), 1000.0, 10.0), t0))
        assertNull(session.appendLocation(LiveLocation(LatLon(-7.6250, 111.1920), 1000.0, -1.0), t0))
        assertNull(session.appendLocation(LiveLocation(LatLon(-7.6250, 111.1920), 1000.0, 85.0), t0))
        assertNull(session.appendLocation(LiveLocation(LatLon(-7.6250, 111.1920), 1000.0, 10.0), t0 - 10_000))

        // Accept 65m pocket/canopy accuracy dip
        session = session.appendLocation(LiveLocation(LatLon(-7.6250, 111.1920), 2100.0, 65.0), t0 + 5_000)!!
        assertEquals(1, session.pointCount)

        // Reject out-of-order fix older than previous point
        assertNull(session.appendLocation(LiveLocation(LatLon(-7.6260, 111.1920), 2120.0, 10.0), t0 + 4_000))

        // Reject pre-resume stale fix after pause -> resume
        val paused = session.pause(t0 + 20_000)
        val resumed = paused.resume(t0 + 60_000)
        assertNull(resumed.appendLocation(LiveLocation(LatLon(-7.6270, 111.1920), 2150.0, 10.0), t0 + 50_000))
    }

    @Test
    fun hikeRecordingManagerRecordsBackgroundBatchWithoutUiAndPersists() {
        val t0 = 1_763_812_800_000L
        LocalFileStore.clearActiveSession()
        HikeRecordingManager.resetForTest()
        try {
            // Stale cached fix (>15s old) is ignored on start
            HikeRecordingManager.updateLiveLocation(
                LiveLocation(LatLon(-7.6200, 111.1900), 2000.0, 8.0),
                epochMs = t0 - 20_000,
            )
            val emptyStart = HikeRecordingManager.start(nowMs = t0)
            assertEquals(0, emptyStart.pointCount)

            // Fresh cached fix (<=15s old) seeds the trailhead point on start
            HikeRecordingManager.resetForTest()
            LocalFileStore.clearActiveSession()
            HikeRecordingManager.updateLiveLocation(
                LiveLocation(LatLon(-7.6250, 111.1920), 2100.0, 10.0),
                epochMs = t0 - 5_000,
            )
            val seeded = HikeRecordingManager.start(sourceFileId = "gpx__track.gpx", nowMs = t0)
            assertEquals(1, seeded.pointCount)

            // Deliver multi-point background batch without any UI involvement
            val batch = listOf(
                LocationSample(LiveLocation(LatLon(-7.6260, 111.1920), 2120.0, 12.0), t0 + 10_000),
                LocationSample(LiveLocation(LatLon(-7.6270, 111.1925), 2140.0, 15.0), t0 + 20_000),
                LocationSample(LiveLocation(LatLon(-7.6280, 111.1930), 2160.0, 20.0), t0 + 30_000),
            )
            HikeRecordingManager.onLocationSamples(batch)

            val active = HikeRecordingManager.session.value
            assertNotNull(active)
            assertEquals(4, active.pointCount)
            assertEquals(LatLon(-7.6280, 111.1930), HikeRecordingManager.liveLocation.value?.coord)

            val persisted = LocalFileStore.readActiveSession()?.let(ActiveHikeSession::deserialize)
            assertNotNull(persisted)
            assertEquals(4, persisted.pointCount)
            assertEquals("gpx__track.gpx", persisted.sourceFileId)

            // Pause ignores background fixes and creates new segment on resume with fresh fix
            HikeRecordingManager.pause(t0 + 40_000)
            HikeRecordingManager.onLocationSample(
                LiveLocation(LatLon(-7.6290, 111.1940), 2180.0, 10.0),
                t0 + 50_000,
            )
            assertEquals(4, HikeRecordingManager.session.value?.pointCount)

            HikeRecordingManager.updateLiveLocation(
                LiveLocation(LatLon(-7.6295, 111.1945), 2200.0, 9.0),
                epochMs = t0 + 118_000,
            )
            val resumed = HikeRecordingManager.resume(t0 + 120_000)
            assertNotNull(resumed)
            assertEquals(2, resumed.segments.size)
            assertEquals(5, resumed.pointCount)
        } finally {
            HikeRecordingManager.resetForTest()
            LocalFileStore.clearActiveSession()
        }
    }
}
