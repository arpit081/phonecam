# PhoneCam

Use an Android phone as a webcam on Windows and Linux, over USB or Wi-Fi. By default it films
with the whole sensor (usually 4:3) at 30 fps, so nothing is cropped off, with stabilization cropping turned off. The app
also lists every rate from 24 to 120 fps that Android offers for the chosen camera; the fast ones may be 16:9. Rate and resolution can
be changed while streaming, over USB and Wi-Fi; `phonecam.py` prints what the phone reports for each camera.

To save battery, the phone's camera is only on while an app on the PC shows the webcam, or while the PC app shows its
preview. On Windows it also films no larger or faster than that app asks for; on Linux, lower the resolution in the phone app instead.

- **Finds the phone by itself.** Over USB there is nothing to set up; for Wi-Fi, scan a QR code once.
- **Encrypted.** Picture and sound travel over TLS, and only paired PCs get in.
- **Phone microphone.** Use it in your video app too.
- **Desk mode.** Point the phone down at a page, drag the four corners, and the picture is straightened.
- **Record on the phone** in full quality while streaming, in every mode, also when the network stalls. The files land in Movies/PhoneCam on the phone.
- **Freeze** the picture, or show a **Be right back** screen. The phone's camera rests meanwhile.


## Download
- [**Windows app**](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.exe)
- [**Linux app**](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.deb) (Debian, Ubuntu, Mint)
- [**Android app**](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.apk)


## Phone (Android 10+)

Build with JDK 17+ and the Android SDK: `cd android && ./gradlew assembleDebug`, then install
`android/app/build/outputs/apk/debug/app-debug.apk`. Open the app once to start it. It works while the phone
is locked, until you tap Stop (in the app or its notification) or swipe the app away. The picture turns with
the phone. The first time, the app asks for the camera, the microphone,
notifications, and to run in the background; an "Allow" button stays on its screen for whatever was denied. Without the
last one, some phones pause the app soon after the screen turns off and Wi-Fi cannot reach it. Over USB, `phonecam.py` wakes the app
itself.

**Forget the paired PC** ends the access of every PC until you pair again.

**Check for updates**, in the phone app and in the PC app, downloads a newer release if there is one. For a new release, raise
`VERSION` in `desktop/phonecam_app.py` and both versions in `android/app/build.gradle.kts`, and use the same version as tag.

## Windows app

Double-click `PhoneCam.exe`. It needs no Python, adb or administrator rights, and connects by itself.

- USB: enable USB debugging on the phone and plug it in. This also pairs it for Wi-Fi.
- Wi-Fi: click **Pair over Wi-Fi** and scan the code with the phone app. You do this once per phone; both must be on the same network.

Then pick "PhoneCam" as the camera in your video app. Closing the window with X keeps PhoneCam running in the tray, next to
the clock; right-click its icon to quit. It keeps its files in `%LOCALAPPDATA%\PhoneCam`.

The phone's microphone needs the free [VB-CABLE](https://vb-audio.com/Cable/) driver, because Windows accepts only signed
drivers as microphones. Install it, switch on **Phone microphone**, and pick "CABLE Output" as the microphone in your video app.

Version 1.2 of the PC app needs version 1.2 of the phone app, and the other way round.

Build it in `desktop`, with `requirements.txt` and `pyinstaller` installed in `desktop/.venv`; the result is `dist/PhoneCam.exe`:

    build.cmd

## Linux app

Install `PhoneCam.deb` with `sudo apt install ./PhoneCam.deb`, or by opening it, and start PhoneCam from the menu. This also
installs the virtual camera (`v4l2loopback`) and `adb`. If no camera is found, restart the PC. With Secure Boot on, Ubuntu
asks for a password during the installation, and for the same one at the next start; without that the camera cannot load.
Apps keep the picture size from when PhoneCam connected; to change it, close them and restart PhoneCam. The phone's microphone
appears as "PhoneCam".

GitHub builds and tests the package on every push and adds it to each release (`.github/workflows/linux.yml`). To build it
yourself, run `desktop/build-linux.sh` on Ubuntu.

## PC, from the command line (Windows and Linux)

1. Virtual camera
   - Windows: nothing to install. `phonecam.py` adds the "PhoneCam" camera for your user the first time it streams.
   - Linux: install `v4l2loopback`, then `sudo modprobe v4l2loopback exclusive_caps=1 card_label=PhoneCam`
2. In `desktop`: `pip install -r requirements.txt` (Python 3.11+)
3. Run `python phonecam.py`. Over USB (needs `adb`, and USB debugging enabled on the phone) it pairs by itself; for Wi-Fi,
   `python phonecam.py --pair` shows the QR code. If the phone is not found, add its address: `--wifi 192.168.1.20`
4. Pick "PhoneCam" in the video app. Restart the app if it was already open the first time or before an update.

`--height 1440` sends a smaller picture that still covers the whole sensor. Use it if Wi-Fi is slow. `--microphone` adds the
phone's microphone.

Tests: `python test_phonecam.py` in `desktop` (stop `phonecam.py` first), `./gradlew testDebugUnitTest` in `android`

## Windows camera

`desktop/phonecam.dll` is built from `desktop/vcam.cpp`. It is a DirectShow camera for 64-bit apps, so 32-bit apps and
the Windows Camera app do not list it. Apps load it from this folder: run `phonecam.py` again after moving the folder.

Rebuild it in `desktop`, with video apps closed, after `pip install ziglang`:

    python -m ziglang c++ -target x86_64-windows-gnu -O2 -s -shared -fno-exceptions -fno-rtti -o phonecam.dll vcam.cpp vcam.def -lole32 -loleaut32 -lstrmiids -luuid -lwinmm

Remove the camera from Windows:

    reg delete "HKCU\Software\Classes\CLSID\{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}" /f
    reg delete "HKCU\Software\Classes\CLSID\{860BB310-5D01-11D0-BD3B-00A0C911CE86}\Instance\{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}" /f


