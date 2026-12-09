package com.dialbird.app.vm.core

@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
internal actual val runtimePlatformName: String = kotlin.native.Platform.osFamily.name
