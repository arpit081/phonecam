<p align="center">
  <img src="docs/hero.png" alt="PhoneCam on an Android phone and on a Windows PC, showing the phone's camera picture">
</p>

<p align="center">
  <a href="https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.exe"><img src="docs/download-windows.png" width="240" alt="Download for Windows"></a>
  &nbsp;
  <a href="https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.apk"><img src="docs/download-android.png" width="240" alt="Download for Android"></a>
</p>

<p align="center">
  <a href="https://github.com/arpit081/phonecam/releases/latest"><img src="https://img.shields.io/github/v/release/arpit081/phonecam?style=flat-square&label=version&labelColor=19191b&color=ff6b2c" alt="Latest version"></a>
  <img src="https://img.shields.io/github/downloads/arpit081/phonecam/total?style=flat-square&labelColor=19191b&color=ff6b2c" alt="Downloads">
  <img src="https://img.shields.io/badge/Android-10%2B-ff6b2c?style=flat-square&labelColor=19191b" alt="Android 10 or newer">
  <img src="https://img.shields.io/badge/Windows-64--bit-ff6b2c?style=flat-square&labelColor=19191b" alt="Windows, 64-bit">
</p>

PhoneCam turns your Android phone into a webcam for your PC, over USB or Wi-Fi. It shows up as a normal camera in your video
app, so you don't need OBS or an account, and it costs nothing.

## Features

<table>
  <tr><td nowrap><b>The whole sensor</b></td><td>Films with everything the sensor sees instead of a cropped part, up to 4K, and up to 120 fps if your phone offers it</td></tr>
  <tr><td nowrap><b>USB or Wi-Fi</b></td><td>Over USB it pairs by itself. For Wi-Fi, scan a QR code once</td></tr>
  <tr><td nowrap><b>Works while locked</b></td><td>Lock the phone and put it on a stand. The stream goes on</td></tr>
  <tr><td nowrap><b>Easy on the battery</b></td><td>The phone's camera is only on while an app, or the preview, shows the picture</td></tr>
  <tr><td nowrap><b>Encrypted</b></td><td>Picture and sound travel over TLS, and only PCs you paired get in</td></tr>
  <tr><td nowrap><b>Phone microphone</b></td><td>Use the phone's microphone in your calls too</td></tr>
  <tr><td nowrap><b>Record on the phone</b></td><td>Saves the full-quality video on the phone while you stream</td></tr>
  <tr><td nowrap><b>Freeze and Be right back</b></td><td>One click when you need a moment</td></tr>
</table>

### Desk mode

Point the phone down at a page and drag four corners onto it. Your call sees it straight, as if scanned.

<img src="docs/desk-mode.png" alt="A page filmed at an angle, and the same page straightened by desk mode">

## Get started

1. Install the [Android app](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.apk) on your phone and open it.
2. Open the [Windows app](https://github.com/arpit081/phonecam/releases/latest/download/PhoneCam.exe). There is nothing to install.
3. Connect the two:
   - **USB:** turn on [USB debugging](https://developer.android.com/studio/debug/dev-options#enable) on the phone and plug it in.
   - **Wi-Fi:** click **Pair over Wi-Fi** on the PC and scan the code with the phone app. Both must be on the same network.
4. Choose **PhoneCam** as the camera in your video app.

<p align="center">
  <img src="docs/pairing.png" width="720" alt="The PC app shows a QR code and three steps for pairing over Wi-Fi">
</p>

> [!IMPORTANT]
> Update the phone app and the PC app together. Version 1.2 does not work with older versions.

## Questions

<details>
<summary><b>My video app doesn't list PhoneCam</b></summary>

Start PhoneCam first, then restart the video app. PhoneCam works in 64-bit apps; 32-bit apps and the Windows Camera app do not
list it.
</details>

<details>
<summary><b>How do I use the phone's microphone?</b></summary>

Windows accepts only signed drivers as microphones, so PhoneCam uses the free [VB-CABLE](https://vb-audio.com/Cable/) driver.
Install it, switch on **Phone microphone** in PhoneCam, and choose **CABLE Output** as the microphone in your video app.
</details>

<details>
<summary><b>Windows says "Windows protected your PC"</b></summary>

The app has no paid signing certificate, so Windows does not know it. Click **More info**, then **Run anyway**. All of the code is
in this repository, and you can [build it yourself](docs/development.md).
</details>

<details>
<summary><b>Wi-Fi stops working when the phone is locked</b></summary>

Some phones pause apps soon after the screen turns off. Tap **Allow Wi-Fi while locked** in the phone app. USB works without it.
</details>

<details>
<summary><b>I closed the window. Is it still running?</b></summary>

Yes, in the tray next to the clock, so your webcam keeps working. Right-click its icon to quit.
</details>

<details>
<summary><b>The picture is slow or dark</b></summary>

In dim light the camera needs longer for each picture, so 60 fps can look slow. Add light or choose 30 fps. If the Wi-Fi is weak,
choose a lower resolution in the phone app, or use USB.
</details>

<details>
<summary><b>Is there a Linux version?</b></summary>

It is experimental and has no download yet. You can [build it from the source](docs/development.md#linux).
</details>

## Help and development

Found a bug or have an idea? [Open an issue](https://github.com/arpit081/phonecam/issues) and mention your phone model.

[How to build, test and release PhoneCam](docs/development.md)
