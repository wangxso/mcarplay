package com.mcarplay.app.ui.car

import android.graphics.SurfaceTexture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DashboardAppTexturesTest {
    @Test
    fun returningFromMusicReusesTheUcarQueueNotThePlayersQueue() {
        val playerTexture = SurfaceTexture(0)
        val mapTexture = SurfaceTexture(0)
        val staleTexture = SurfaceTexture(0)
        try {
            val textures = DashboardAppTextures(playerTexture, mapTexture)
            val component = "com.autonavi.minimap/com.autonavi.map.activity.SplashActivity"
            val candidates = dashboardAppLaunchAttempts("com.autonavi.minimap", component, preferPortraitMapEntry = false)
            assertSame(mapTexture, textures.forAppDisplay(candidates.first().destroyContentOnRemoval))
            assertSame(playerTexture, textures.forAppDisplay(false))
            assertSame(mapTexture, textures.forAppDisplay(candidates.first().destroyContentOnRemoval))
            assertSame(playerTexture, textures.forAppDisplay(candidates.last().destroyContentOnRemoval))
            assertTrue(textures.contains(mapTexture))
            assertFalse(textures.contains(staleTexture))
        } finally {
            playerTexture.release()
            mapTexture.release()
            staleTexture.release()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun oneBufferQueueCannotBeSharedByTheTwoVirtualDisplays() {
        val texture = SurfaceTexture(0)
        try {
            DashboardAppTextures(texture, texture)
        } finally {
            texture.release()
        }
    }
}
