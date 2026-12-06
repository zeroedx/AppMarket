package com.app.market.data.install

internal data class InstalledApk(val versionCode: Long, val lastUpdateTime: Long) {
    fun matchesInstall(expectedVersion: Long, startedAt: Long): Boolean =
        startedAt > 0L && lastUpdateTime > startedAt &&
                (expectedVersion <= 0L || versionCode == expectedVersion)
}
