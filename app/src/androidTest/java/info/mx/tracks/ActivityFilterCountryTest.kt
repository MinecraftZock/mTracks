package info.mx.tracks

import android.Manifest
import android.database.Cursor
import android.graphics.Bitmap
import android.widget.ListView
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.captureToBitmap
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import info.mx.core_generated.sqlite.MxInfoDBContract.Countrycount
import info.mx.tracks.base.BaseSyncTest
import info.mx.tracks.settings.ActivityFilterCountry
import org.hamcrest.Description
import org.hamcrest.TypeSafeMatcher
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith


@RunWith(AndroidJUnit4::class)
class ActivityFilterCountryTest : BaseSyncTest<ActivityFilterCountry>() {

    @get:Rule
    val grantPermissionRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION
    )

    @Test
    fun smokeTestSimplyStart() {
        startActivity<ActivityFilterCountry>()

        onView(withId(R.id.action_settings_filter_country)).perform(click())
        Thread.sleep(1000)

        // This is the first time settings activity with always changed version number
        //onView(isRoot()).captureToBitmap().writeToTestStorage("${javaClass.simpleName}_${nameRule.methodName}-1")
//        Espresso.pressBack()
        onView(isRoot())
            .perform(captureToBitmap { bitmap: Bitmap -> bitmap.writeToTestStorage("${javaClass.simpleName}_${nameRule.methodName}-2") })
        onView(withId(android.R.id.list)).perform(swipeDown())
        onView(isRoot())
            .perform(captureToBitmap { bitmap: Bitmap -> bitmap.writeToTestStorage("${javaClass.simpleName}_${nameRule.methodName}-3") })
        onData(country("AU"))
            .inAdapterView(isAssignableFrom(ListView::class.java))
            .perform(click())
        Thread.sleep(1000)
        onData(country("AU"))
            .inAdapterView(isAssignableFrom(ListView::class.java))
            .onChildView(withId(R.id.chkFilterCountry))
            .check(matches(isChecked()))
        onView(isRoot())
            .perform(captureToBitmap { bitmap: Bitmap -> bitmap.writeToTestStorage("${javaClass.simpleName}_${nameRule.methodName}-4") })

        onView(withId(android.R.id.list)).perform(swipeDown())
        onView(withId(android.R.id.list)).perform(swipeDown())
        onView(withId(android.R.id.list)).perform(swipeDown())
        onView(withId(android.R.id.list)).perform(swipeDown())
        onData(country("US"))
            .inAdapterView(isAssignableFrom(ListView::class.java))
            .perform(click())
        Thread.sleep(1000)
        onData(country("US"))
            .inAdapterView(isAssignableFrom(ListView::class.java))
            .onChildView(withId(R.id.chkFilterCountry))
            .check(matches(isChecked()))
        onView(isRoot())
            .perform(captureToBitmap { bitmap: Bitmap -> bitmap.writeToTestStorage("${javaClass.simpleName}_${nameRule.methodName}-5") })
    }

    private fun country(code: String) = object : TypeSafeMatcher<Any>() {
        override fun matchesSafely(item: Any): Boolean =
            item is Cursor && item.getString(item.getColumnIndexOrThrow(Countrycount.COUNTRY)) == code

        override fun describeTo(description: Description) {
            description.appendText("country ").appendValue(code)
        }
    }
}
