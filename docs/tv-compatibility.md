# Use on TV: compatibility

| TV | How it opens | Status |
| --- | --- | --- |
| Samsung (Tizen) | By itself, after choosing Allow on the TV | Confirmed on an AU7700 (2021) |
| LG (webOS) | By itself, after choosing Allow on the TV | Not confirmed on a real set |
| Google TV: TCL, Sony, Philips, Hisense, Panasonic and others | By itself, with a code the first time; the TV needs a browser | Not confirmed on a real set |
| Older Panasonic Viera, without encrypted pairing | By itself | Tested against a simulated TV only |
| Philips Saphi and Titan, Hisense VIDAA, newer Panasonic, Roku and others | Kodo TV shows up among the TV's sources (DLNA), with the TV's own interface | Not confirmed on a real set |

Remote: arrows, OK, Back, numbers, channel up and down, and playback keys. The codes follow the tables
of [Samsung](https://developer.samsung.com/smarttv/develop/guides/user-interaction/remote-control.html)
and [LG](https://webostv.developer.lge.com/develop/guides/magic-remote). Each TV browser decides which
keys it passes on; arrows, OK and Back are enough for everything.

"Use on TV" is meant to go on with the phone's screen off, and is the best way to do that.

## Android screen mirroring

While the phone mirrors its screen (Miracast, Smart View, Google Cast), the player gives the TV the video
alone, through Android's `Presentation`, and the phone shows its controls. "Darken the phone's screen"
turns the phone black at the lowest brightness: the picture stays on the TV and mirroring stays connected.

The power button is another matter. Most phones turn mirrored displays off together with their own, and no
app can prevent that. The player then goes on playing (wake lock and foreground service), so phones that keep
mirroring with the screen off also keep the picture. If the TV disconnects, playback pauses.

## Samsung sets that ignore the address

Sets with the renamed browser (`3202010022079`) accept the command that opens an address, but only
older ones act on it. For the others the app opens the browser, points at its address bar and types
the address, as the remote would. Whether the TV asks for the page decides if a way worked.

## What shows up over the video

Nothing, while it plays. A bar with the title shows while a video loads, and again only when the picture and
the sound have really stopped. A lost connection is only acted on after everything already received has been
played. The sound waits for the first picture, for up to four seconds, on browsers that count pictures. The
message with "Try again" comes after the last attempt.

## Videos the TV's browser cannot play

The page retries first. If the browser refuses the format, or plays it without sound, the phone hands
the video to the TV's built-in player (DLNA AVTransport), which knows more formats, and waits for it to
report that it is playing. Resuming works there, but progress is not reported back. Nothing is
converted: a format neither player knows stays unavailable, and the page says so. Lack of sound is only
noticed on browsers that count decoded audio.

## Any other browser

"Open in a browser" in the same sheet turns TV mode on and only shows the address, for a computer or
a TV the app cannot open by itself. `localhost` cannot replace it: on a TV it means the TV.

## Smooth playback

The phone reads up to 32 MiB of a film ahead of the TV, and when the provider drops or stalls it asks for
the rest from the same byte. A provider that takes long to send its first byte gets 30 seconds,
because asking again would only start the wait over. Live channels start about four segments behind the live edge in the bundled
player. Quality follows the connection only when a channel offers several; a film is a single file.

## Browsing and changing channel

The home has a row for every category and the lists have no limit: items are asked for a little before they
come into view. Holding an arrow moves at most ten times a second, and what a slow TV queued meanwhile is
dropped, so the list stops when the arrow is released. On TV browsers that turn the arrows into a pointer,
reaching an edge brings one more row and OK on the bar at the edge brings the next; resting there moves
nothing. While a row can still
go back, its left bar covers the menu beside it, so the pointer reaches it like the right one. Back goes to
the top.
A channel number opens as soon as no longer number could match, or 0.9 seconds after the last digit.

## Phones that freeze apps

Some makers freeze apps about a minute after the screen goes off, even with a foreground service.
The app asks to be left out of battery optimization, and the TV page signals the phone every few
seconds during playback. TV mode turns itself off ten minutes after the last request.
