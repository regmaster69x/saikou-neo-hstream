# Saikou Neo source: Hstream

Hstream (hstream.moe) source for Saikou Neo: server-rendered search and episode lists, /player/api stream lookup, per-resolution DASH manifests (720/1080/2160) with English .ass subtitles.

## Add it to Saikou Neo

1. Open **Settings › Sources › Add a source**.
2. Paste the link to this repository's `source.json` from the latest release:

   ```
   <the list link you were given>
   ```

   or the short code from the release notes.
3. Tick **Hstream**, choose **Add**, then **Check**.

Built from the Saikou Neo extension template (API version 5). Run **Actions › Release** to publish a new version after raising `source.version` in `gradle.properties` and adding a section to `CHANGELOG.md`.
