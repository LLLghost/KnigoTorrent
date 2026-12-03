# Booktor

[Читать по-русски](README.ru.md)

Booktor is an Android app for browsing book catalogs and downloading individual books from BitTorrent archives. If a torrent includes an INPX index, Booktor can build a local catalog and fetch only the torrent pieces needed for the selected book instead of downloading the entire archive. It also supports OPDS catalogs.

## Quick start

1. Install the APK from [GitHub Releases](https://github.com/LLLghost/KnigoTorrent/releases) or [build it from source](#build-from-source). New builds use beta version numbers. If the current beta is not listed yet, build it from source.
2. Open **Catalog (Каталог)**, tap **Add a source (Добавить источник)** or **+**, and select a ZIP file, torrent file, magnet link, or OPDS catalog.
3. Find a book and open its details. Choose **Download book**, **Choose an edition**, or **Download collection**, then select the language, edition, or format as prompted. Downloaded books appear on the **Shelf (Полка)**.

Booktor is in beta. **0.1.0-beta.1** is newer than **2.4.2** on Android: the internal build number increased from 20 to 21. An in-place update still requires the same application ID and signing key. See [update compatibility (Russian)](RELEASING.md#совместимость-с-предыдущими-apk).

The interface follows Android's primary language by default: Russian for Russian, English otherwise. Choose **Settings → App language** to override it. This does not change book titles or the languages of editions.

Indexing runs in the background while the app is minimized. Allow notifications when prompted to see indexing progress. Android can still limit background work; if indexing is interrupted, reopen Booktor to resume the saved queue.

In **Settings → Book ratings**, download a ratings pack or let Booktor update it automatically on unmetered Wi-Fi. A local `.jsonl.gz` can still be imported manually. FantLab remains the preferred rating source; when no matching local rating is available, Booktor can look it up online.

**Discover** shows named shelves from your catalogs and public lists from Open Library. Booktor matches online lists to locally available books. Recent download genres affect shelf order on the device; download history does not leave the app.

[User guide (Russian)](USAGE.md) · [Changelog (Russian)](CHANGELOG.md) · [Contributing (Russian)](CONTRIBUTING.md)

## Requirements and limitations

- Android 8.0+ (API 26) on **ARM64** or **x86-64**. On Android 8–9, you select the destination for a single file when saving it. Saving a multi-file audiobook requires Android 10 or later.
- The default edition supports ZIP/ZIP64, ISO 9660/Joliet, and OPDS 1.2/2.0. The optional `rar` edition adds support for single-volume, unencrypted RAR4 archives. RAR5, multi-volume RAR, and encrypted RAR are not supported.
- You can search imported torrent catalogs offline. Downloading a book that is not cached requires available peers. BitTorrent transfers whole pieces, so the transfer size can exceed the book size.
- Booktor does not include books, catalogs, torrent files, or magnet links. Add only sources and materials you are allowed to use.
- Online metadata lookup uses FantLab and Open Library. For details about network requests and OPDS authentication, see the [privacy notes (Russian)](SECURITY.md#приватность).

## Build from source

Install **JDK 17**, **Android SDK Platform 35**, and **Build Tools 35.0.0**. Set `ANDROID_HOME` or set `sdk.dir` in an untracked `local.properties` file. The first build needs internet access to fetch tools and dependencies, including JARs from FrostWire's Maven repository.

```sh
./gradlew assembleOpenSourceDebug
```

On Windows, use `gradlew.bat assembleOpenSourceDebug`. The APK is in `app/build/outputs/apk/openSource/debug/`. This is a debug build, not a signed release.

For RAR4 support, run `assembleRarDebug`. Its APK is in `app/build/outputs/apk/rar/debug/`. The two editions use the same application ID by default. To install a build alongside the main app, add `-PparallelInstall`. See the [release checklist (Russian)](RELEASING.md#совместимость-с-предыдущими-apk) for update compatibility and package suffixes.

## License

Booktor's own code is released under the [MIT License](LICENSE). Dependencies have their own licenses. The `openSource` edition excludes Junrar; the optional `rar` edition includes it under separate UnRAR terms. See the [dependency breakdown (Russian)](docs/dependencies.md) and the third-party notices in the source and APK.
