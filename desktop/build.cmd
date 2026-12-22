@echo off
rem Builds dist\PhoneCam.exe with adb from the Android SDK inside.
cd /d "%~dp0"
set ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools
.venv\Scripts\pyinstaller --noconfirm --onefile --windowed --name PhoneCam --specpath build ^
  --add-data "%~dp0phonecam.dll;files" --add-data "%ADB%\adb.exe;files" --add-data "%ADB%\AdbWinApi.dll;files" ^
  --add-data "%ADB%\AdbWinUsbApi.dll;files" --add-data "%ADB%\libwinpthread-1.dll;files" --add-data "%ADB%\NOTICE.txt;files" ^
  phonecam_app.py
