package com.dialbird.app.data.ingest

import android.content.Context
import java.io.File

fun GuideHealthStore(context: Context): GuideHealthStore =
    GuideHealthStore(File(context.applicationContext.filesDir, GuideHealthStore.FILE_NAME))
