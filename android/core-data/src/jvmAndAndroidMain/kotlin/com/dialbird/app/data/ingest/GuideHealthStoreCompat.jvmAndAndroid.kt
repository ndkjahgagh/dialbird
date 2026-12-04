package com.dialbird.app.data.ingest

import okio.Path.Companion.toOkioPath
import java.io.File

fun GuideHealthStore(storageFile: File?): GuideHealthStore =
    GuideHealthStore(storagePath = storageFile?.toOkioPath())
