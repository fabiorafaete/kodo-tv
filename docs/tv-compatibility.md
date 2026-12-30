# Playing on the TV: compatibility

The phone finds the TV on the Wi-Fi and commands the TV's own player (DLNA AVTransport). Browsing happens on
the phone; the picture is on the TV.

| TV | Status |
| --- | --- |
| Samsung, LG, Panasonic, Philips, Sony and others with DLNA | Expected to work. Only a simulated TV has been tested so far |
| Google TV and Roku sets without a DLNA player | Not found |

## What stays connected

Only "Disconnect from the TV" (player, TV list or notification) ends the connection. Leaving the player,
locking the phone, a provider that drops, a video that does not open, and changing channel, film, series or
episode do not. After a drop the TV returns to what was on it last, at the same place.

The phone relays the video, so it must stay on the Wi-Fi. The app asks to be left out of battery
optimization, as some makers freeze apps with the screen off.

Most TVs give up a video paused for some minutes. The phone then waits: play on the remote gives the TV the
video again at the same place, as long as nothing else was opened there and the TV tries to open it. Some TVs
may leave their player altogether, and then only the app brings the video back.

## What goes on by itself

Only episodes: the next one starts when one ends. A film stops at its end, and a channel never changes by
itself, even when it goes off the air.

## Changing what is on

The picture of the old video stays, paused, until the new one is ready. On TVs that accept a queue the change
goes through it (`SetNextAVTransportURI`, then `Next`), as many close and reopen their player when given
another address outright. A TV that refuses or ignores `Next` gets the address outright from then on, until it
is connected again. Only tried on a simulated TV so far.

## The TV's remote

- Play, pause, forward and back work on films and episodes.
- Next goes to the next episode, film or channel, on TVs that accept a queue (`SetNextAVTransportURI`).
- Previous: DLNA cannot report it. TVs go back to the start instead, so two returns to the start within
  eight seconds go to the previous one. Not confirmed on a real set.

## Formats

Whatever the TV's own player knows; nothing is converted. HLS playlists are joined into a single MPEG-TS or
MP4, as few TVs understand them. A format the TV refuses is reported and the TV stays connected. Channels of
extension providers, DRM, RTMP and RTSP only play on the phone.

## Accounts with a single connection

The old video lets go of the provider before the new one is asked for, and what is queued is only asked for
when the TV really goes to it.

## Android screen mirroring

While the phone mirrors its screen (Miracast, Smart View, Google Cast), the player gives the TV the video
alone, through Android's `Presentation`, and the phone shows its controls. "Darken the phone's screen"
turns the phone black at the lowest brightness: the picture stays on the TV and mirroring stays connected.

The power button is another matter. Most phones turn mirrored displays off together with their own, and no
app can prevent that. The player then goes on playing (wake lock and foreground service), so phones that keep
mirroring with the screen off also keep the picture. If the TV disconnects, playback pauses.
