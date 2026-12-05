# Brydge Fix

Brydge Fix restores trackpad input on a Samsung Galaxy Z Fold7 paired with a Brydge 12.3 Pro+ keyboard for Surface. The APK appears as **Brydge Trackpad** on Android. It has been tested on the Fold7, including in Samsung DeX. Other keyboards and Android builds have not been verified.

## Install

1. Download `Brydge-Trackpad.apk` from [Releases](../../releases/latest) and install it on Android 14 or newer.
2. Pair the Brydge in Android Bluetooth settings and enable the trackpad with **Fn + Left Alt** if it is off.
3. Install and start [Shizuku](https://shizuku.rikka.app/guide/setup/). On a stock phone, you can start it using Wireless debugging or from a computer over USB debugging. Start Shizuku again after a phone reboot.
4. Open **Brydge Trackpad**, tap **Start relay**, and approve the Shizuku request. Look for the connected status before using the trackpad.

One-finger pointer movement, two-finger scrolling and three-finger gestures use Android's native trackpad handling. Enable **Tap dragging** in the app to double-tap and drag. That toggle changes Android's system-wide trackpad setting.

For a game such as Hearthstone that shows a pointer but ignores clicks, select it under **Touch mode apps** and enable **Brydge Touch mode** in Android Accessibility settings. The optional service observes window focus and routes trackpad clicks as touch inside selected app content. Regular trackpad use does not require the Accessibility service. Android may ask you to allow restricted settings for a sideloaded Accessibility service.

## How it works

The keyboard exposes separate Bluetooth HID services for keys and its precision touchpad. The relay subscribes to the trackpad reports and feeds them into Android through a virtual HID device using `/dev/uhid`. Shizuku provides the required system access. The keyboard's firmware is untouched. The DeX window resizer is a separate project.

## Build

Use PowerShell 7, a JDK supported by your Android Build Tools with Java 17 compilation support, and an Android SDK with platform `android-37.0` and Build Tools `36.0.0`. Set `ANDROID_HOME` and `JAVA_HOME`, or pass the paths explicitly.

```powershell
./build.ps1
```

The script fetches its dependencies and creates `build/Brydge-Trackpad-unsigned.apk`. To install a local build, sign it with Android SDK `apksigner` and a key you control. Android requires the same signing key to update an existing installation.

Shizuku API 13.1.5 is distributed under the [MIT License](third_party/Shizuku-API.txt).
