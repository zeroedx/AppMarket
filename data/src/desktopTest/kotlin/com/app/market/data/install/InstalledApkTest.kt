package com.app.market.data.install

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstalledApkTest {
    @Test
    fun anExistingCopyOfTheRequestedVersionDoesNotConfirmReinstallation() {
        assertFalse(InstalledApk(versionCode = 12, lastUpdateTime = 100).matchesInstall(12, 200))
    }

    @Test
    fun aNewInstallationOfTheRequestedVersionConfirmsSuccess() {
        assertTrue(InstalledApk(versionCode = 12, lastUpdateTime = 300).matchesInstall(12, 200))
    }

    @Test
    fun anotherVersionInstalledDuringTheTaskDoesNotConfirmIt() {
        assertFalse(InstalledApk(versionCode = 13, lastUpdateTime = 300).matchesInstall(12, 200))
    }

    @Test
    fun aRequestWithoutAVersionStillRequiresANewInstallation() {
        assertFalse(InstalledApk(versionCode = 12, lastUpdateTime = 100).matchesInstall(0, 200))
        assertTrue(InstalledApk(versionCode = 12, lastUpdateTime = 300).matchesInstall(0, 200))
    }
}
