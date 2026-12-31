# AIOStreams IEC

An unofficial, experimental fork of [AIOStreams](https://github.com/Viren070/AIOStreams) whose Android TV app
passes **Dolby Digital**, **Dolby TrueHD (Atmos)**, **DTS** and **DTS-HD** to your receiver as IEC 61937, the way Kodi's
"AudioTrack (IEC)" output does. It is not affiliated with or supported by the AIOStreams developer.

It may help if your device plays these formats in Kodi but not in the official app.

## Download

- [**32-bit ARM (`armeabi-v7a`)**](https://github.com/og-geez/aiostreams-passthrough-iec61937/releases/download/android/aiostreams-iec-armeabi-v7a.apk): most streaming sticks, including the onn 4K Streaming Stick. Downloader code: **5478048**
- [**64-bit ARM (`arm64-v8a`)**](https://github.com/og-geez/aiostreams-passthrough-iec61937/releases/download/android/aiostreams-iec-arm64-v8a.apk): not tested on a device yet. Downloader code: **5110265**

On a TV or stick, you can enter the code in the [Downloader](https://www.aftvnews.com/downloader/documentation/) app by AFTVnews
instead of typing the link. If one won't install, try the other.

It installs beside the official app and updates itself from this repository.

## Setup

1. Install the APK for your device and allow installing from unknown sources if Android asks.
2. Sign in to your AIOStreams instance, as in the official app.
3. Set **Settings > Player > Engine** to **ExoPlayer**. The mpv engine is unchanged.
4. **Settings > Audio > Pass through as IEC 61937** is on by default while surround passthrough is on. Turn it off
   to use your device's own passthrough, as the official app does.

You need a receiver or soundbar that decodes the format, on a connection that carries it (HDMI, or eARC
through a TV).

## Updates

The app updates itself from this repository. The code of new official Android nightlies reaches the **Nightly** channel first,
untested, and the **Stable** channel once passthrough has been checked on it. Stay on Stable unless you want to
help test: the app's update settings pick the channel.

## What has been tested

| Format | Status |
| --- | --- |
| TrueHD | Works on an onn 4K Streaming Stick (2026), Android 14 |
| DTS-HD MA | Works on the same device |
| Dolby Digital, DTS | Works on the same device |
| 96 kHz DTS and DTS-HD | Implemented, not confirmed on a device |
| DTS-HD High Resolution, DTS:X | Implemented, not confirmed on a device |

Dolby Digital Plus (E-AC3) behaves as in the official app.

## Reporting a problem

[Open an issue](https://github.com/og-geez/aiostreams-passthrough-iec61937/issues/new/choose). Say which device, Android version and receiver you have, the file's audio format, what the receiver showed,
and send a report from the app. Please don't report this build's problems to the official project.

## Source and license

The changes are in
[`packages/android/exoplayer`](../packages/android/exoplayer/src/main/kotlin/io/github/viren070/aiostreams/exoplayer/audio).
AIOStreams is licensed under the [AGPL-3.0](../LICENSE). The IEC 61937 packing is ported from
[Kodi](https://github.com/xbmc/xbmc) (GPL-2.0-or-later); the TrueHD seamless-branch handling derives, through
Kodi, from LAV Filters by Hendrik Leppkes.

As with AIOStreams itself, this app hosts and distributes no content. You are responsible for what you play.
