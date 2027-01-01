# CouchCorgi for Android

The source code of the Android and Android TV app of [CouchCorgi](https://couchcorgi.com), a media server with live TV built in.

This is version 1.12.1, the same as the app offered at couchcorgi.com. The app shows CouchCorgi's pages over a native player (Media3). The website, the server and the Windows app are separate programs and are not part of this repository.

## Build it

You need JDK 17 and the Android SDK (platform 35, build tools 34.0.0).

To try it, without a signing key:

```
./gradlew assembleDebug -Ptesters -PtestServer=https://app.couchcorgi.com
```

The apps are then in `app/build/outputs/apk/debug`.

For a release, make a key of your own with the alias `streambridge`, and a file `release.properties` beside this one:

```
server=https://your.address
keystore=your.jks
password=the password of the key and of its file
```

Then run `./gradlew assembleRelease`. Android refuses an app signed with your key as an update of ours, so remove ours first.

- `-Ptesters` makes the edition offered at couchcorgi.com, with an app id of its own.
- `-PtestServer` is the address it opens.
- `-PwasServer` is an earlier address, whose saved settings move over (see `Moved.kt`).

The app was called StreamBridge before, and the code still uses that name.

## The reader

`app/src/main/assets/reader` holds the page that opens saved books and comics without a connection. It is a separate program that the app shows in its web view, and it lies here the way it was built, as in the app. It uses [foliate-js](https://github.com/johnfactotum/foliate-js), [pdf.js](https://github.com/mozilla/pdf.js), [node-unrar-js](https://github.com/YuJianrong/node-unrar.js) and WordNet, each under its own license: see `licenses`, `dict/LICENSE.txt` and `converter-licence.txt` in that folder.

## License

GNU General Public License, version 3. See [LICENSE](LICENSE). The app contains Jellyfin's build of the Media3 FFmpeg decoder for Dolby, DTS and TrueHD sound, which is under the same license. Its source is at [jellyfin/jellyfin-androidx-media](https://github.com/jellyfin/jellyfin-androidx-media).

The license covers the app's code, not the reader page. It does not give permission to use the CouchCorgi name or logo for something else.

## Questions

Write to support@couchcorgi.com or ask on [Discord](https://discord.gg/CEdgx4fKQk).
