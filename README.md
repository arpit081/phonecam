# PhoneCam

Use an Android phone as a webcam on Windows and Linux, over USB or Wi-Fi. By default it films
with the whole sensor (usually 4:3) at 30 fps, so nothing is cropped off, with stabilization cropping turned off. The app
also lists every rate from 24 to 120 fps that Android offers for the chosen camera; the fast ones may be 16:9. Rate and resolution can
be changed while streaming, over USB and Wi-Fi; `phonecam.py` prints what the phone reports for each camera.

On Windows the phone's camera is only on while an app on the PC shows the webcam, and it films no larger or faster than
that app asks for. On Linux it stays on while `phonecam.py` runs.


## Download
- [**Windows app**](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.exe)
- [**Android app**](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.apk)


## Phone (Android 10+)

Build with JDK 17+ and the Android SDK: `cd android && ./gradlew assembleDebug`, then install
`android/app/build/outputs/apk/debug/app-debug.apk`. Open the app once to start it. It works while the phone
is locked, until you tap Stop (in the app or its notification) or swipe the app away. The picture turns with
the phone. The first time, the app asks for the camera,
notifications, and to run in the background; an "Allow" button stays on its screen for whatever was denied. Without the
last one, some phones pause the app soon after the screen turns off and Wi-Fi cannot reach it. Over USB, `phonecam.py` wakes the app
itself. The code stays the same, also after reinstalling an app built with the same signing key.

## Windows app

Double-click `PhoneCam.exe`, enter the code shown on the phone and click Connect. It needs no Python, adb or administrator
rights, remembers the settings, and connects by itself the next time it opens. Keep the window open or minimized while you
use the webcam. It keeps its files in `%LOCALAPPDATA%\PhoneCam`.

Build it in `desktop`, with `requirements.txt` and `pyinstaller` installed in `desktop/.venv`; the result is `desktop/dist/PhoneCam.exe`:

    build.cmd

## PC, from the command line (Windows and Linux)

1. Virtual camera
   - Windows: nothing to install. `phonecam.py` adds the "PhoneCam" camera for your user the first time it streams.
   - Linux: install `v4l2loopback`, then `sudo modprobe v4l2loopback exclusive_caps=1 card_label=PhoneCam`
2. In `desktop`: `pip install -r requirements.txt` (Python 3.11+)
3. Run it with the code shown on the phone:
   - USB: `python phonecam.py CODE` (needs `adb`, and USB debugging enabled on the phone)
   - Wi-Fi: `python phonecam.py CODE --wifi 192.168.1.20`
4. Pick "PhoneCam" in the video app. Restart the app if it was already open the first time or before an update.

`--height 1440` sends a smaller picture that still covers the whole sensor. Use it if Wi-Fi is slow. `--rotate 180` turns the picture further.

Wi-Fi video and the code are not encrypted, so use Wi-Fi mode only on a network you trust.

Tests: `python test_phonecam.py` in `desktop` (stop `phonecam.py` first), `./gradlew testDebugUnitTest` in `android`

## Windows camera

`desktop/phonecam.dll` is built from `desktop/vcam.cpp`. It is a DirectShow camera for 64-bit apps, so 32-bit apps and
the Windows Camera app do not list it. Apps load it from this folder: run `phonecam.py` again after moving the folder.

Rebuild it in `desktop`, with video apps closed, after `pip install ziglang`:

    python -m ziglang c++ -target x86_64-windows-gnu -O2 -s -shared -fno-exceptions -fno-rtti -o phonecam.dll vcam.cpp vcam.def -lole32 -loleaut32 -lstrmiids -luuid -lwinmm

Remove the camera from Windows:

    reg delete "HKCU\Software\Classes\CLSID\{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}" /f
    reg delete "HKCU\Software\Classes\CLSID\{860BB310-5D01-11D0-BD3B-00A0C911CE86}\Instance\{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}" /f


