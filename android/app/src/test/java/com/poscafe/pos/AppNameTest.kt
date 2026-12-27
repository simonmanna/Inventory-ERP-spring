package com.poscafe.pos

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.backup.BackupRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app is called AXEN ERP; what a phone saved under the old name keeps working. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AppNameTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("app-name-test", Context.MODE_PRIVATE)

    @Test
    fun `the phone shows the new name under the icon`() {
        assertEquals(DeviceConfig.APP_NAME, context.packageManager.getApplicationLabel(context.applicationInfo).toString())
    }

    @Test
    fun `a till without a business name shows the new name, also when the old one was saved for it`() {
        prefs.edit().clear().commit()
        val config = DeviceConfig(context, prefs)
        assertEquals("AXEN ERP", config.businessName)
        prefs.edit().putString("businessName", "POS CAFE").commit()
        assertEquals("AXEN ERP", config.businessName)
        config.businessName = "Corner Shop"
        assertEquals("Corner Shop", config.businessName)
    }

    @Test
    fun `backups made under the old name are still ours`() {
        assertTrue(BackupRepository.isBackupFile("axen-corner-shop-20261227-1200.posbak"))
        assertTrue(BackupRepository.isBackupFile("poscafe-corner-shop-20261201-1200.posbak"))
        assertFalse(BackupRepository.isBackupFile("holiday.jpg"))
    }
}
