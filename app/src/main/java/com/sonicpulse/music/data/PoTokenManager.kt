package com.sonicpulse.music.data

import org.schabi.newpipe.extractor.services.youtube.PoTokenProvider
import org.schabi.newpipe.extractor.services.youtube.PoTokenResult

object PoTokenManager : PoTokenProvider {

    override fun getWebClientPoToken(videoId: String): PoTokenResult? {
        val token = AccountPrefs.poToken.trim()
        val visitor = AccountPrefs.visitorData.trim()
        if (token.isEmpty() || visitor.isEmpty()) {
            return null
        }
        return PoTokenResult(visitor, token, token)
    }
}
