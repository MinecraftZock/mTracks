package info.mx.tracks

import android.graphics.Bitmap
import androidx.test.espresso.Espresso
import androidx.test.espresso.IdlingRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.maps.GoogleMap
import com.robotoworks.mechanoid.db.SQuery
import info.mx.core_generated.prefs.MxPreferences
import info.mx.core_generated.sqlite.MxInfoDBContract.Tracks
import info.mx.core_generated.sqlite.TracksRecord
import info.mx.tracks.base.BaseSyncTest
import info.mx.tracks.common.SecHelper
import info.mx.tracks.map.FragmentMapScroll
import info.mx.tracks.map.MapIdlingResource
import info.mx.tracks.trackdetail.ActivityTrackEdit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class TrackEditMarkerTest : BaseSyncTest<ActivityTrackEdit>() {
    private companion object {
        const val MAX_CHANNEL_DELTA = 8
        const val MAX_DIFFERING_PIXELS_PER_THOUSAND = 1
    }

    @Before
    fun registerMap() {
        skipFirstAppUsage()
        IdlingRegistry.getInstance().register(MapIdlingResource.countingIdlingResource)
    }

    @After
    fun unregisterMap() {
        IdlingRegistry.getInstance().unregister(MapIdlingResource.countingIdlingResource)
    }

    @Test
    fun testMarkerCameraAndHintIgnoreUsageCounter() {
        val track = requireNotNull(
            SQuery.newQuery().expr(Tracks.TRACKNAME, SQuery.Op.EQ, "2B Racing MX Park")
                .selectFirst<TracksRecord>(Tracks.CONTENT_URI)
        )
        val originalCount = MxPreferences.instance.markerShowLongClickText
        var firstCapture: Bitmap? = null
        try {
            for (count in listOf(0, 100)) {
                MxPreferences.instance.edit().putMarkerShowLongClickText(count).commit()
                startActivity<ActivityTrackEdit>(restTrackId = track.id)
                val ready = CountDownLatch(1)
                val mapLoaded = CountDownLatch(1)
                val actualMap = AtomicReference<GoogleMap>()
                requireNotNull(activityScenario).onActivity { activity ->
                    val edit = requireNotNull(activity.supportFragmentManager.findFragmentById(R.id.fragment_container))
                    val fragment = edit.childFragmentManager.findFragmentById(R.id.map_edit) as FragmentMapScroll
                    fragment.getMapAsync {
                        it.setOnMapLoadedCallback { mapLoaded.countDown() }
                        actualMap.set(it)
                        ready.countDown()
                    }
                }
                assertTrue("Edit map did not become ready", ready.await(10, TimeUnit.SECONDS))
                assertTrue("Edit map did not finish rendering", mapLoaded.await(30, TimeUnit.SECONDS))
                Espresso.onIdle()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val camera = requireNotNull(actualMap.get()).cameraPosition
                    assertEquals(SecHelper.entcryptXtude(track.latitude), camera.target.latitude, 0.00001)
                    assertEquals(SecHelper.entcryptXtude(track.longitude), camera.target.longitude, 0.00001)
                    assertEquals(15f, camera.zoom, 0.001f)
                    assertEquals(count, MxPreferences.instance.markerShowLongClickText)
                }
                val capture = captureMapSnapshot(requireNotNull(actualMap.get()))
                val previous = firstCapture
                if (previous == null) {
                    firstCapture = capture
                } else {
                    assertTrue(
                        "Marker rendering changed with the hint usage counter",
                        visuallyMatches(previous, capture)
                    )
                }
                requireNotNull(activityScenario).close()
                activityScenario = null
                Espresso.onIdle()
                assertTrue("Closed edit map leaked a load", MapIdlingResource.countingIdlingResource.isIdleNow)
            }
        } finally {
            MxPreferences.instance.edit().putMarkerShowLongClickText(originalCount).commit()
        }
    }

    private fun captureMapSnapshot(map: GoogleMap): Bitmap {
        val captured = AtomicReference<Bitmap?>()
        val complete = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            map.snapshot {
                captured.set(it)
                complete.countDown()
            }
        }
        assertTrue("Edit map snapshot was not produced", complete.await(10, TimeUnit.SECONDS))
        return requireNotNull(captured.get()) { "Edit map snapshot was empty" }
    }

    private fun visuallyMatches(first: Bitmap, second: Bitmap): Boolean {
        if (first.width != second.width || first.height != second.height) return false

        val pixelCount = first.width * first.height
        val firstPixels = IntArray(pixelCount)
        val secondPixels = IntArray(pixelCount)
        first.getPixels(firstPixels, 0, first.width, 0, 0, first.width, first.height)
        second.getPixels(secondPixels, 0, second.width, 0, 0, second.width, second.height)

        var differentPixels = 0
        for (index in firstPixels.indices) {
            val a = firstPixels[index]
            val b = secondPixels[index]
            if (
                abs(((a shr 16) and 0xff) - ((b shr 16) and 0xff)) > MAX_CHANNEL_DELTA ||
                abs(((a shr 8) and 0xff) - ((b shr 8) and 0xff)) > MAX_CHANNEL_DELTA ||
                abs((a and 0xff) - (b and 0xff)) > MAX_CHANNEL_DELTA
            ) {
                differentPixels++
            }
        }

        return differentPixels.toLong() * 1000 <=
            pixelCount.toLong() * MAX_DIFFERING_PIXELS_PER_THOUSAND
    }
}
