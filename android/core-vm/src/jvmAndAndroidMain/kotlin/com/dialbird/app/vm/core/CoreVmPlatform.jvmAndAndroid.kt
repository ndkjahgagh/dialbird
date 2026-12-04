package com.dialbird.app.vm.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.Locale

internal actual val vmIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformActiveLocaleTag(): String = Locale.getDefault().toLanguageTag()
