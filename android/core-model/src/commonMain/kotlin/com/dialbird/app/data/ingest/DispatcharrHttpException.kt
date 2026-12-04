package com.dialbird.app.data.ingest

import okio.IOException

class DispatcharrHttpException(val code: Int) : IOException("HTTP $code")
