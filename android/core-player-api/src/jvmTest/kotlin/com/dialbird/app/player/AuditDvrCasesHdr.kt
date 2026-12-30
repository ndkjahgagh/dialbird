package com.dialbird.app.player
import kotlin.test.*
class AuditDvrCasesHdr {
    @Test fun decoderNameDoesNotImplyDolbyVision() {
        val result = SharedMpvHdrUtils.classifyHdr(primaries="bt.709",gamma="bt.1886",videoCodec="AV1 (dav1d)",videoFormat="av1",strictTransferMode=false)
        assertEquals("SDR",result.hdrFormat)
    }
    @Test fun maxCllIsNotDynamicMetadata() {
        val result = SharedMpvHdrUtils.classifyHdr(primaries="bt.2020",gamma="pq",videoCodec="hevc",maxCllHint="2094",strictTransferMode=false)
        assertEquals("HDR10",result.hdrFormat)
    }
}
