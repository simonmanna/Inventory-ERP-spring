package com.inventoryerp.field

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The name under the icon and on the sign-in form starts with AXEN in every language of the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AppNameTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private fun name() = app.getString(R.string.app_name)

    @Test
    fun `the phone shows the name under the icon`() {
        assertEquals("AXEN Site Measure", app.packageManager.getApplicationLabel(app.applicationInfo).toString())
    }

    @Test
    @Config(qualifiers = "am")
    fun `in Amharic`() = assertTrue(name(), name().startsWith("AXEN ") && name() != "AXEN Site Measure")

    @Test
    @Config(qualifiers = "ar")
    fun `in Arabic`() = assertTrue(name(), name().startsWith("AXEN ") && name() != "AXEN Site Measure")
}
