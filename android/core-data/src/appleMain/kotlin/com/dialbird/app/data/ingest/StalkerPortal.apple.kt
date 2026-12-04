package com.dialbird.app.data.ingest

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StalkerPortalBase actual constructor()

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class StalkerPortalCompanionBase actual constructor() {
    fun endpoints(raw: String) = StalkerPortal.endpointsParsed(raw)
}
