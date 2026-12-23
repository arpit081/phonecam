#!/bin/sh
# Builds dist/PhoneCam.deb on Debian or Ubuntu. Needs requirements.txt and pyinstaller installed.
set -e
cd "$(dirname "$0")"
VERSION=$(sed -n 's/^VERSION = "\([0-9.]*\)".*/\1/p' phonecam_app.py)
ROOT=build/deb
rm -rf "$ROOT" dist/phonecam
pyinstaller --noconfirm --onedir --windowed --name phonecam --specpath build \
  --add-data "$PWD/icon.png:." --add-data "$PWD/lens.png:." --hidden-import PIL._tkinter_finder phonecam_app.py

mkdir -p "$ROOT/DEBIAN" "$ROOT/opt" "$ROOT/usr/bin" "$ROOT/usr/share/applications" "$ROOT/usr/lib/modules-load.d" "$ROOT/usr/lib/modprobe.d" "$ROOT/usr/share/icons/hicolor/256x256/apps"
cp icon.png "$ROOT/usr/share/icons/hicolor/256x256/apps/phonecam.png"
cp -r dist/phonecam "$ROOT/opt/phonecam"
ln -s /opt/phonecam/phonecam "$ROOT/usr/bin/phonecam"
echo v4l2loopback > "$ROOT/usr/lib/modules-load.d/phonecam.conf"
echo "options v4l2loopback exclusive_caps=1 card_label=PhoneCam" > "$ROOT/usr/lib/modprobe.d/phonecam.conf"
cat > "$ROOT/usr/share/applications/phonecam.desktop" <<END
[Desktop Entry]
Type=Application
Name=PhoneCam
Comment=Use your phone as a webcam
Exec=/usr/bin/phonecam
Icon=phonecam
Categories=AudioVideo;Video;
StartupWMClass=PhoneCam
END
cat > "$ROOT/DEBIAN/control" <<END
Package: phonecam
Version: $VERSION
Architecture: amd64
Maintainer: PhoneCam <https://github.com/arpit081/phonecam>
Depends: v4l2loopback-dkms, adb, ca-certificates, xdg-utils, libx11-6, libxft2, libxss1, pulseaudio-utils
Recommends: android-sdk-platform-tools-common
Section: video
Priority: optional
Description: Use an Android phone as a webcam over USB or Wi-Fi
END
cat > "$ROOT/DEBIAN/postinst" <<'END'
#!/bin/sh
# Not a reason to fail the installation: it loads at the next start of the PC.
modprobe v4l2loopback || true
END
chmod 755 "$ROOT/DEBIAN/postinst"
chmod -R u+rwX,go+rX,go-w "$ROOT"
dpkg-deb --root-owner-group --build "$ROOT" dist/PhoneCam.deb
