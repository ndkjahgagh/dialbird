package com.dialbird.app.vm.core

import android.app.Application
import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.dialbird.app.i18n.AppLocaleContext

/** Localised string lookup port, so controllers can be unit-tested on the JVM. */
interface Strings {
    fun str(@StringRes id: Int, vararg args: Any): String
    fun quantity(@PluralsRes id: Int, count: Int, vararg args: Any): String
}

/** Production [Strings]: resolves against the in-app language via [AppLocaleContext]. */
class AndroidStrings(private val app: Application) : Strings {
    private fun localizedCtx(): Context = AppLocaleContext.wrap(app)

    override fun str(@StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) localizedCtx().getString(id) else localizedCtx().getString(id, *args)

    override fun quantity(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        if (args.isEmpty()) localizedCtx().resources.getQuantityString(id, count, count)
        else localizedCtx().resources.getQuantityString(id, count, *args)
}
