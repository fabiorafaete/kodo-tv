package com.m3u.data.repository.match

import com.m3u.data.database.model.Channel
import com.m3u.data.repository.programme.ChannelWithProgramme

/** Where the matches of a playlist can be found. Telling what is a match is up to the caller. */
interface MatchRepository {
    /** Everything in the saved guide of these categories named like "one x another". */
    suspend fun getVersusProgrammes(
        playlistUrl: String,
        categories: List<String>,
    ): List<ChannelWithProgramme>

    /**
     * The channels these categories have on the server right now. Servers keep a few channels with
     * the match and its time as the name, and change them every day, so the saved ones may be old.
     * Empty when the server does not answer.
     */
    suspend fun refreshChannels(
        playlistUrl: String,
        categories: List<String>,
    ): List<Channel>

    /** Downloads the guide when it is over or getting old, and goes on doing it once a day. */
    suspend fun keepGuideFresh(playlistUrl: String)
}
