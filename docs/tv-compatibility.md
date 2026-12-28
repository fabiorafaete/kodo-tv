# Use on TV: compatibility

| TV | How it opens | Status |
| --- | --- | --- |
| Samsung (Tizen) | By itself, after choosing Allow on the TV | Not confirmed on a real set |
| LG (webOS) | By itself, after choosing Allow on the TV | Not confirmed on a real set |
| Google TV: TCL, Sony, Philips, Hisense, Panasonic and others | By itself, with a code the first time; the TV needs a browser | Not confirmed on a real set |
| Older Panasonic Viera, without encrypted pairing | By itself | Tested against a simulated TV only |
| Philips Saphi and Titan, Hisense VIDAA, newer Panasonic, Roku and others | Kodo TV shows up among the TV's sources (DLNA), with the TV's own interface | Not confirmed on a real set |

Remote: arrows, OK, Back, numbers, channel up and down, and playback keys. The codes follow the tables
of [Samsung](https://developer.samsung.com/smarttv/develop/guides/user-interaction/remote-control.html)
and [LG](https://webostv.developer.lge.com/develop/guides/magic-remote). Each TV browser decides which
keys it passes on; arrows, OK and Back are enough for everything.

"Use on TV" is meant to go on with the phone's screen off. Android screen mirroring is different: its
picture is the phone's screen, so it stops when the screen turns off, and the app only keeps the sound.
