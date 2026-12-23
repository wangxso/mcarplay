package com.mcarplay.app.settings

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class InternetNetworkPrefsStorageTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        settings().edit().clear().commit()
    }

    @After
    fun tearDown() {
        settings().edit().clear().commit()
    }

    @Test
    fun legacyPersistedValuesKeepTheirMeaningWithoutBeingOverwritten() {
        settings().edit().putString(KEY_NETWORK, "phone").commit()
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.get(context))
        assertEquals("phone", settings().getString(KEY_NETWORK, null))

        settings().edit().putString(KEY_NETWORK, "car").commit()
        assertEquals(InternetNetwork.CAR, InternetNetworkPrefs.get(context))
        assertEquals("car", settings().getString(KEY_NETWORK, null))

        settings().edit().putString(KEY_NETWORK, "unknown-old-value").commit()
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.get(context))
        assertEquals("unknown-old-value", settings().getString(KEY_NETWORK, null))
    }

    @Test
    fun unsetResolvesToPhoneAndExplicitSetStoresStorageValue() {
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.get(context))

        InternetNetworkPrefs.set(context, InternetNetwork.AUTO)
        assertEquals("auto", settings().getString(KEY_NETWORK, null))
        assertEquals(InternetNetwork.AUTO, InternetNetworkPrefs.get(context))

        InternetNetworkPrefs.set(context, InternetNetwork.PHONE)
        assertEquals("phone", settings().getString(KEY_NETWORK, null))
        assertEquals(InternetNetwork.PHONE, InternetNetworkPrefs.get(context))

        InternetNetworkPrefs.set(context, InternetNetwork.CAR)
        assertEquals("car", settings().getString(KEY_NETWORK, null))
        assertEquals(InternetNetwork.CAR, InternetNetworkPrefs.get(context))
    }

    private fun settings() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private companion object {
        const val KEY_NETWORK = "internet_network"
    }
}
