package info.mx.tracks

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.annotation.UiThreadTest
import androidx.test.ext.junit.runners.AndroidJUnit4
import info.mx.tracks.trackdetail.FragmentTrackDetail
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenWebSiteTest {
    @Test
    @UiThreadTest
    fun opensWebsiteWithoutQueryingPackageVisibility() {
        val activity = RecordingActivity()

        FragmentTrackDetail.openWebSite(activity, "http://www.msc-feuchtwangen.de")

        assertEquals(listOf("http://www.msc-feuchtwangen.de"), activity.urls)
    }

    @Test
    @UiThreadTest
    fun preservesHttps() {
        val activity = RecordingActivity()

        FragmentTrackDetail.openWebSite(activity, "https://www.msc-feuchtwangen.de")

        assertEquals(listOf("https://www.msc-feuchtwangen.de"), activity.urls)
    }

    @Test
    @UiThreadTest
    fun retriesWithHttpsWhenAddressHasNoScheme() {
        val activity = RecordingActivity(rejectHttp = true)

        FragmentTrackDetail.openWebSite(activity, "www.msc-feuchtwangen.de")

        assertEquals(
            listOf("http://www.msc-feuchtwangen.de", "https://www.msc-feuchtwangen.de"),
            activity.urls
        )
    }

    private class RecordingActivity(private val rejectHttp: Boolean = false) : Activity() {
        val urls = mutableListOf<String>()

        override fun getPackageManager(): PackageManager {
            throw AssertionError("Opening a website must not require package visibility")
        }

        override fun startActivity(intent: Intent) {
            assertEquals(Intent.ACTION_VIEW, intent.action)
            urls.add(intent.dataString!!)
            if (rejectHttp && intent.data?.scheme == "http") {
                throw ActivityNotFoundException("No HTTP handler")
            }
        }
    }
}
