# Customizable Dash Cam for Android (Kotlin)

Dual-camera (rear + front) dash cam with loop recording, SD-card-first storage,
speed/time/GPS overlay, impact lock and parking mode. Everything is adjustable in Settings.

NOTE: this code was written without being compiled or run on a device. Expect to fix a few small
errors on first build (paste them to Claude and they can be fixed quickly).

## Requirements
- Android Studio (Windows, Mac or Linux), Android 11+ phone (API 30+)
- Both cameras at once only works if the phone supports "concurrent cameras" (many recent
  Samsung, Pixel, Xiaomi, OnePlus phones do). Otherwise the app records the rear camera only.

## Build
1. Android Studio > New Project > "Empty Views Activity", Kotlin, package `com.example.dashcam`,
   Minimum SDK API 30.
2. Delete the generated MainActivity.kt and res/layout/activity_main.xml.
3. Copy the contents of this folder's `app/src/main/` over your project's `app/src/main/`
   (java/com/example/dashcam/*.kt, res/layout, res/xml, res/values/arrays.xml, AndroidManifest.xml).
   Keep your template's other res/values files (themes, colors, strings).
4. In `app/build.gradle.kts` set `compileSdk = 34` (or higher), `minSdk = 30`, and add:

```kotlin
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-effects:$camerax")
}
```
5. Run on your phone (enable Developer options > USB debugging).

## First-run checklist
- Allow Camera, Microphone, Location and Notifications.
- Settings > Battery > set the app to "Unrestricted" so Android doesn't kill it while driving.
- Insert the SD card (if your phone has one) and leave "Save to" on "SD card first".
- Open the app, press Record. You can then switch to navigation; recording continues.

## Features and where they live
- Video: camera mode, resolution, fps, bitrate, audio (Settings > Video)
- Storage: SD first / internal only, storage limit, clip length; oldest unlocked clips are deleted
  automatically (loop recording); falls back to internal memory if the SD card is missing or full
- Overlay: date/time, speed (km/h or mph), GPS coordinates, custom text, top/bottom
- Impact: sensitivity slider; locks the current clips when triggered. Lock button locks manually
- Parking mode: Parking button, or automatic after the car has been still for N minutes (GPS).
  Cameras are off while watching; a bump starts a recording of N seconds
- Auto-start: "Start recording when app opens", or launch the app with intent action
  `com.example.dashcam.START` from Tasker / Samsung Modes & Routines / Automate (e.g. on car Bluetooth)

## Android limits to know about
- Dual-camera video is usually capped around 720p per camera at 30 fps; 1080p/4K/60 fps work in
  single-camera mode.
- Android doesn't let apps start the camera from the background, so the app must be opened (by you
  or by a Tasker/Routines action) to begin. Once started, it records with the screen off.
- Parking mode has no pre-roll: recording begins after the bump, so the first second or so is missed.
  It also uses GPS and motion sensors continuously, so keep the phone on a charger.
- The overlay is burned into the video using CameraX OverlayEffect. If the phone can't combine it with
  dual-camera recording, the app records without the overlay and says so on screen.
- Only the SD card's app folder is used (Android/data/com.example.dashcam/files/DashCam); clips are
  deleted if the app is uninstalled. Copy them off or use Share to keep them.
- USB drives are not supported in this version.
