package com.dialbird.app.vod

import android.content.Context
import android.net.Uri
import com.dialbird.app.data.ingest.IptvHttpClient

fun IptvVodRepository(
    appContext: Context,
    httpClient: IptvHttpClient = IptvHttpClient(),
): IptvVodRepository {
    val appCtx = appContext.applicationContext ?: appContext
    return IptvVodRepository(
        localStreamOpener = { uriString ->
            appCtx.contentResolver.openInputStream(Uri.parse(uriString))
        },
        httpClient = httpClient,
    )
}
