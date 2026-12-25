# Iris

An Android app for older Panasonic Lumix cameras with WiFi, as a replacement for Panasonic Image App.
Written for and tried on a Lumix G81 (also sold as G80 and G85) and a GX800 (GX850, GF9). Other models
that work with Image App may work too, because Iris reads what a camera can do from the camera itself.

Not affiliated with or endorsed by Panasonic. Lumix is a trademark of Panasonic. Use it at your own risk.

## What it does

- Joins the camera's WiFi from inside the app.
- Shows the photos on the card and saves JPEG, RAW and video to `DCIM/Iris/<camera>`, also with the
  screen off. "Save new" fetches only what you have not saved yet.
- Live view, upright or fullscreen, with tap to focus, a focus magnifier, aperture, shutter speed, ISO,
  white balance, burst, an interval timer and video.
- Records a GPS track on the phone and has the camera write the positions into its photos.
- Uploads new photos to your own server over Tailscale.

It needs Android 10 or newer. There is no Google Play Services in it.

## Build it

Open this folder in Android Studio, let it sync, plug in the phone with USB debugging on, press Run.
Or on the command line, with the Android SDK installed:

    ./gradlew :app:installDebug
    ./gradlew :core:test

On the camera, open Wi-Fi, Wi-Fi Function, New Connection, Remote Shooting & View. In Iris, tap Find my camera.

To try it without a camera, run `python3 tools/fake_camera.py` on a laptop with the phone on the same
WiFi, open More ways to connect and enter `<laptop ip>:8080`. A firewall may block port 8080, on Fedora
for example `sudo firewall-cmd --add-port=8080/tcp` opens it until the next reboot.

## Layout

| Path | What it is |
| --- | --- |
| `core/` | The camera protocol in plain Kotlin. No Android code, so its tests run on a laptop. |
| `app/` | The Android part: WiFi, the background service and the screens. |
| `nas/` | The receiver for the NAS and its installer. |
| `tools/probe.py` | Asks a real camera what it supports and saves the answers. |
| `tools/fake_camera.py` | A pretend camera for trying the app. |

A good order to read the code in: `CameraReply.kt`, `CamCgi.kt`, `CameraSession.kt`, `PhotoList.kt`, `CameraFiles.kt`,
`LiveFrame.kt`, `Exposure.kt`, `CameraMenu.kt`, `LiveView.kt`, `IntervalTimer.kt`, `GeoTrack.kt`, then
`WifiLink.kt`, `CameraConnection.kt`, `KeepAlive.kt`, `Gallery.kt`, `PhotoStore.kt`, `Shoot.kt`, `GpsLog.kt`.

## Who lives how long

Android destroys a screen whenever it likes, so nothing important may belong to one.

| Lives as long as | What |
| --- | --- |
| the screen | `ShootScreen`, `GalleryScreen` and so on. They only show state and pass on taps. |
| the session with one camera | `Gallery`, `Shoot`. They end when the camera's WiFi goes away. |
| the app's process | `CameraConnection`, `KeepAlive`, `GpsLog`, all held by `IrisApp`. |

`KeepAliveService` keeps the process itself alive while `KeepAlive` has work on its list.

## What the real cameras taught us

- The GX800 stopped a RAW download after 60% and then answered 404 for every file, about 12 seconds
  after the last status request. So the session keeps asking for the status during downloads.
- Version 0.2 froze the GX800 when the photo grid opened. Its file server handles one client at a
  time, so requests now queue, every connection is closed after use, and a list page is 10 shots.
- A download counts as finished only when its size matches the camera's `X-FILE_SIZE` header.
- Files arrive at about 1.8 MB/s: roughly 4 seconds for a JPEG and 11 for a RAW.
- The GX800 has no manual exposure for video. 4K Photo in its Start/Stop version does the job instead.
- The photo list only works in playback mode, and it may answer HTTP 500 when the card is empty.
- The camera's WiFi has the same name as the camera, e.g. `GX800-A1B2C3`. The last six digits are half
  of its hardware address, so leave them out when you share a log.
- The live view header holds every focus box together with the colour to draw it in.

## Not yet confirmed on a real camera

These follow what others published about the protocol:

- White balance in Kelvin: Iris first chooses "colour temperature" and then sends the number.
- Tap to focus: on a G7 a remote touch only refocuses while the AF area is Touch AF, so Iris switches to it.
- The focus magnifier, and holding the shutter for a burst.
- Writing GPS positions. This changes the photos on the card, so try it on one with nothing important first.

## Probe a camera

1. On the camera: Wi-Fi, Wi-Fi Function, New Connection, Remote Shooting & View.
2. Join the camera's WiFi on the laptop.
3. Run `python3 tools/probe.py` and accept the connection on the camera if it asks.

It saves `probe-<model>.txt`. It takes no photos, deletes nothing and changes no settings.
The camera's hardware address is blanked out. Git ignores these files anyway.

## Upload to your own server

Copy the `nas` folder to a Linux machine that is in your Tailscale network and run
`sudo bash install.sh /srv/photos` there, with the folder you want. It prints the address and the token
to enter in the app. Uploads land in `Iris/<camera>` in that folder.

The receiver can only add files. It never overwrites one: a different photo with the same name
is stored as `P1000001-2.JPG`. It listens on the Tailscale address only, which also does the encryption,
so do not put it on the open internet. `install.sh` says at the top how to remove it.

## Where your data is

Iris talks to your camera and to the server you enter, and to nothing else. The GPS track, the WiFi
passwords of your cameras and the upload token stay in the app's private storage on the phone and are left
out of Android's cloud backup. The camera's WiFi speaks plain http, because the cameras know nothing better.

## Thanks

The protocol is not documented by Panasonic. These projects worked out parts of it:
[GMaster](https://github.com/Rambalac/GMaster),
[lumix-remote](https://github.com/stylesuxx/lumix-remote),
[panasonic-html-image-app](https://github.com/auberginehill/panasonic-html-image-app),
[lumixproto](https://github.com/cleverfox/lumixproto),
[lumix-upnp-dump](https://github.com/klausweiss/lumix-upnp-dump) and
[leica-geotagging](https://github.com/johnathana/leica-geotagging).
No code of theirs is in here.
