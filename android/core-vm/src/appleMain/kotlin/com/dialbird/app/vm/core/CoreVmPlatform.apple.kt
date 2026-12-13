package com.dialbird.app.vm.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier

internal actual val vmIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformActiveLocaleTag(): String =
    NSLocale.currentLocale.localeIdentifier
        .substringBefore('@')
        .replace('_', '-')
        .trim()
        .ifEmpty { "en" }
