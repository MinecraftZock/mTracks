package info.mx.tracks

import androidx.test.ext.junit.runners.AndroidJUnit4
import info.mx.core.ops.ImportIdlingResource.SyncDiagnostics
import info.mx.tracks.base.screenshotSyncFailureMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.net.UnknownHostException

@RunWith(AndroidJUnit4::class)
class SyncDiagnosticsTest {
    @Test
    fun reportsFailureAndResetsBetweenAttempts() {
        val diagnostics = SyncDiagnostics()
        assertEquals("sync operation has not started", diagnostics.phase)

        diagnostics.start()
        diagnostics.updatePhase("downloading tracks")
        diagnostics.recordError(UnknownHostException("backend unavailable"))
        diagnostics.updatePhase("syncing ratings")
        diagnostics.fail(IllegalStateException("HTTP 503"))

        assertEquals("downloading tracks: UnknownHostException: backend unavailable", diagnostics.firstError)
        assertEquals("failed during syncing ratings: IllegalStateException: HTTP 503", diagnostics.phase)

        diagnostics.start()
        assertEquals("starting sync", diagnostics.phase)
        assertNull(diagnostics.firstError)
    }

    @Test
    fun screenshotFailureIncludesSyncErrorAndPrerequisites() {
        val diagnostics = SyncDiagnostics()
        diagnostics.start()
        diagnostics.updatePhase("downloading tracks")
        diagnostics.fail(IllegalStateException("HTTP 503"))

        assertEquals(
            "Screenshot setup requires a successful sync and a populated country table; " +
                "phase=failed during downloading tracks: IllegalStateException: HTTP 503, " +
                "firstError=downloading tracks: IllegalStateException: HTTP 503, " +
                "lastSyncTime=0, importIdle=true, countryCount=0",
            screenshotSyncFailureMessage(diagnostics, 0, true, 0)
        )
    }
}
