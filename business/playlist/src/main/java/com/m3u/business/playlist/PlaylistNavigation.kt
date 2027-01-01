package com.m3u.business.playlist

import android.net.Uri
import androidx.navigation.NavController
import androidx.navigation.NavOptions

const val PLAYLIST_ROUTE_PATH = "playlist_route"

object PlaylistNavigation {
    const val TYPE_URL = "url"

    /** The category to open at. Without it, the first one. */
    const val TYPE_CATEGORY = "category"

    const val PLAYLIST_ROUTE =
        "$PLAYLIST_ROUTE_PATH/{$TYPE_URL}?$TYPE_CATEGORY={$TYPE_CATEGORY}"

    internal fun createPlaylistRoute(url: String, category: String?): String {
        val route = "$PLAYLIST_ROUTE_PATH/$url"
        return if (category == null) route else "$route?$TYPE_CATEGORY=$category"
    }
}

fun NavController.navigateToPlaylist(
    playlistUrl: String,
    category: String? = null,
    navOptions: NavOptions? = null,
) {
    val encodedUrl = Uri.encode(playlistUrl)
    val route = PlaylistNavigation.createPlaylistRoute(encodedUrl, category?.let(Uri::encode))
    this.navigate(route, navOptions)
}
