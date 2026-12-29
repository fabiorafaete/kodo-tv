# Kodo TV

IPTV player for Android phones and tablets, made to be simple for anybody and to work with screen
readers. It ships no channels: you add your own list. The interface is in Brazilian Portuguese and
other languages.

## Features

- Opens M3U lists (link or file) and Xtream servers (address, user and password).
- Connects to Emby and Jellyfin servers.
- Live channels, movies and series, with categories and one search for everything.
- Programme guide (EPG), favourites and resuming where you left off.
- **Play on TV**: sends the video to a TV of the same Wi-Fi, which also obeys its own remote. See
  [TV compatibility](docs/tv-compatibility.md).
- Search by voice.
- Tells you when there is a new version and updates from inside the app.
- Backup and restore of lists and channels.

## Build

Needs JDK 17 and the Android SDK. The app runs on Android 11 or newer.

```
tools/prepare.sh
./gradlew :app:smartphone:assembleDebug
```

The APK ends up in `app/smartphone/build/outputs/apk/debug/`.

## Layout

| Folder | Content |
| --- | --- |
| `app/smartphone` | Phone and tablet interface |
| `business` | State and rules of each screen |
| `data` | Database, lists, network, playback, casting and updates |
| `core` | Shared components |
| `rust` | Casting, sync and the local server of the phone's player |
| `extension` | Extension API ([documentation](docs/extensions/README.md)) |
| `i18n` | Texts and translations |

See [how to publish a version](docs/releases.md) and [AGENTS.md](AGENTS.md) before changing code.

## License

[GNU General Public License v3.0](LICENSE). Credits in [NOTICE](NOTICE).
