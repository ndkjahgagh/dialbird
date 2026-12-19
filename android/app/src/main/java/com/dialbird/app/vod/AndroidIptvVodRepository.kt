package com.dialbird.app.vod

import android.content.Context
import androidx.core.net.toUri
import com.dialbird.app.data.ingest.IptvHttpClient

fun IptvVodRepository(
    appContext: Context,
    httpClient: IptvHttpClient = IptvHttpClient(),
): IptvVodRepository {
    val appCtx = appContext.applicationContext ?: appContext
    return IptvVodRepository(
        localStreamOpener = { uriString ->
            appCtx.contentResolver.openInputStream(uriString.toUri())
        },
        httpClient = httpClient,
    )
}
