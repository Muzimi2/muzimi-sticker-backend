package io.muzimi.studio.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BootstrapTest {
    @Test
    fun offlineBootstrapIsSharedAndSafeOnBothPlatforms() {
        val snapshots = StudioPlatform.entries.map(StudioBootstrap::offline)

        assertEquals(listOf("Android", "Windows"), snapshots.map { it.platformLabel })
        assertTrue(snapshots.all { it.appName == StudioBootstrap.APP_NAME })
        assertTrue(snapshots.all { it.phaseLabel == "Phase 1 · 双端工程骨架" })
        assertTrue(snapshots.all { it.connection == ConnectionMode.Offline })
        assertTrue(snapshots.all { it.isOffline })
        assertTrue(snapshots.all { !it.remoteWritesAllowed })
        assertTrue(snapshots.all { !it.credentialsStored })
        assertTrue(snapshots.all { it.sections.map(BootstrapSection::title) == listOf("审核台", "贴纸库", "工作台", "任务") })
        snapshots.forEach { snapshot ->
            assertEquals(emptyList<String>(), BootstrapContract.violations(snapshot))
            assertTrue(BootstrapContract.isValid(snapshot))
        }
    }

    @Test
    fun contractRejectsOnlineOrWriteEnabledBootstrap() {
        val base = StudioBootstrap.offline(StudioPlatform.Android)

        assertFalse(BootstrapContract.isValid(base.copy(connection = ConnectionMode.Online)))
        assertFalse(BootstrapContract.isValid(base.copy(remoteWritesAllowed = true)))
        assertFalse(BootstrapContract.isValid(base.copy(credentialsStored = true)))
        assertFalse(BootstrapContract.isValid(base.copy(appName = "Another App")))
        assertFalse(BootstrapContract.isValid(base.copy(sections = emptyList())))
        assertFalse(BootstrapContract.isValid(base.copy(platformLabel = "Unknown")))
        assertFalse(BootstrapContract.isValid(base.copy(phaseLabel = " ")))
        assertTrue(BootstrapContract.violations(base.copy(remoteWritesAllowed = true)).isNotEmpty())
    }
}
