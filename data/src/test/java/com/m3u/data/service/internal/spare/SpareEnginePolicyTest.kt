package com.m3u.data.service.internal.spare

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpareEnginePolicyTest {
    @Test
    fun `enters for formats and codecs, not for the network`() {
        assertTrue(SpareEnginePolicy.canHelpWith(PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertTrue(SpareEnginePolicy.canHelpWith(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertFalse(SpareEnginePolicy.canHelpWith(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertFalse(SpareEnginePolicy.canHelpWith(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertFalse(SpareEnginePolicy.canHelpWith(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED))
    }

    @Test
    fun `opens only network addresses without protection`() {
        assertTrue(canOpen("http://tv.example/1.ts"))
        assertTrue(canOpen("HTTPS://tv.example/1.m3u8"))
        assertFalse(canOpen("file:///data/data/com.m3u.smartphone/databases/m3u"))
        assertFalse(canOpen("edl://%5%/etc/"))
        assertFalse(canOpen(""))
        assertFalse(SpareEnginePolicy.canOpen("http://tv.example/1", isProtected = true, isFromProvider = false))
        assertFalse(SpareEnginePolicy.canOpen("http://tv.example/1", isProtected = false, isFromProvider = true))
    }

    @Test
    fun `notices a picture or a sound that nothing can decode`() {
        assertTrue(SpareEnginePolicy.isMissingDecoder(listOf(VIDEO to false, AUDIO to true)))
        assertTrue(SpareEnginePolicy.isMissingDecoder(listOf(VIDEO to true, AUDIO to false)))
        assertFalse(SpareEnginePolicy.isMissingDecoder(listOf(VIDEO to true, VIDEO to false, AUDIO to true)))
        assertFalse(SpareEnginePolicy.isMissingDecoder(listOf(AUDIO to true)))
        assertFalse(SpareEnginePolicy.isMissingDecoder(emptyList<Pair<Int, Boolean>>()))
    }

    private fun canOpen(url: String) =
        SpareEnginePolicy.canOpen(url, isProtected = false, isFromProvider = false)

    private companion object {
        const val VIDEO = C.TRACK_TYPE_VIDEO
        const val AUDIO = C.TRACK_TYPE_AUDIO
    }
}
