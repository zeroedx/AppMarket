package com.app.market.ui.util

import androidx.compose.runtime.Composable
import com.app.market.platform.UiPlatform
import com.app.market.resources.Res
import com.app.market.resources.download
import com.app.market.resources.install
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/** 无法直接安装时，使用「下载」提示用户保存安装包。 */
@Composable
fun installActionText(): String {
    val uiPlatform = koinInject<UiPlatform>()
    return stringResource(
        if (uiPlatform.packageInstallationSupported) Res.string.install else Res.string.download,
    )
}
