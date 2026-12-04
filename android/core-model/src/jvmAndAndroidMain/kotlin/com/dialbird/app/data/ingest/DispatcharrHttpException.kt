package com.dialbird.app.data.ingest

class DispatcharrHttpException(val code: Int) : java.io.IOException("HTTP $code")
