# Development

| Folder | What is in it |
|---|---|
| `android/` | The phone app, in Kotlin |
| `desktop/` | The PC app, in Python, and the Windows camera, in C++ |

The protocol between the two is described at the top of `StreamService.kt`.

## Phone app

Needs JDK 17+ and the Android SDK:

    cd android
    ./gradlew assembleDebug

Then install `android/app/build/outputs/apk/debug/app-debug.apk`.

## PC app

Needs Python 3.11+. In `desktop`, with `requirements.txt` and `pyinstaller` installed in `desktop/.venv`:

    build.cmd

The result is `dist/PhoneCam.exe`. It keeps its files in `%LOCALAPPDATA%\PhoneCam`.

### From the command line

`python phonecam.py` streams without the window. Over USB it needs `adb` and pairs by itself.

| Option | What it does |
|---|---|
| `--pair` | Shows the QR code that pairs a phone over Wi-Fi |
| `--wifi 192.168.1.20` | Uses the phone at this address, if it is not found by itself |
| `--height 1440` | Limits the picture height, for slow Wi-Fi. It still covers the whole sensor |
| `--microphone` | Also uses the phone's microphone |

## Linux

Experimental. On Ubuntu or Debian, with `requirements.txt` and `pyinstaller` installed, this builds `desktop/dist/PhoneCam.deb`:

    sh desktop/build-linux.sh

Install it with `sudo apt install ./PhoneCam.deb`. It also installs the virtual camera (`v4l2loopback`) and `adb`. If no camera is
found, restart the PC. With Secure Boot on, Ubuntu asks for a password during the installation, and for the same one at the next
start; without that the camera cannot load.

To run it from the source instead, install `v4l2loopback`, then:

    sudo modprobe v4l2loopback exclusive_caps=1 card_label=PhoneCam

Apps keep the picture size from when PhoneCam connected; to change it, close them and restart PhoneCam. The camera always films
in the size chosen on the phone. The phone's microphone appears as "PhoneCam".

## Tests

    python test_phonecam.py          # in desktop, with PhoneCam closed
    ./gradlew testDebugUnitTest      # in android

## Windows camera

`desktop/phonecam.dll` is a DirectShow camera for 64-bit apps, built from `desktop/vcam.cpp`. PhoneCam adds it for your Windows
user when it starts. Apps load it from its folder, so run PhoneCam again after moving that folder.

Rebuild it in `desktop`, with video apps closed, after `pip install ziglang`:

    python -m ziglang c++ -target x86_64-windows-gnu -O2 -s -shared -fno-exceptions -fno-rtti -o phonecam.dll vcam.cpp vcam.def -lole32 -loleaut32 -lstrmiids -luuid -lwinmm

Remove the camera from Windows:

    reg delete "HKCU\Software\Classes\CLSID\{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}" /f
    reg delete "HKCU\Software\Classes\CLSID\{860BB310-5D01-11D0-BD3B-00A0C911CE86}\Instance\{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}" /f

## Release

Raise `VERSION` in `desktop/phonecam_app.py` and both versions in `android/app/build.gradle.kts`, and use the same version as the
tag. The files must be called `PhoneCam.exe` and `PhoneCam.apk`, because the apps' update buttons look for them.
