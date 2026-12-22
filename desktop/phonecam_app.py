"""The PhoneCam window: phonecam.py without the terminal. Built into PhoneCam.exe and PhoneCam.deb, see README."""
import argparse
import filecmp
import glob
import json
import os
import queue
import re
import shutil
import ssl
import sys
import threading
import time
import tkinter as tk
import urllib.request
import webbrowser
from tkinter import font, ttk

import phonecam

VERSION = "1.1"  # also of PhoneCam.deb; keep it equal to the tag of the release on GitHub
FILE = "PhoneCam.exe" if sys.platform == "win32" else "PhoneCam.deb"
RELEASE = "https://api.github.com/repos/arpit081/phonecam/releases/latest"
DOWNLOAD = f"https://github.com/arpit081/phonecam/releases/latest/download/{FILE}"
DATA = os.path.join(os.environ.get("LOCALAPPDATA") or os.path.expanduser("~/.config"), "PhoneCam")
SETTINGS = os.path.join(DATA, "settings.json")
HELP = {
    "usb": "Open PhoneCam on the phone and plug in the USB cable. USB debugging must be on: in the phone's Settings, "
           "tap Build number 7 times, then turn on USB debugging in Developer options.",
    "wifi": "Open PhoneCam on the phone. The phone and this PC must be on the same Wi-Fi. "
            "The video is not encrypted, so only use a network you trust.",
}


def unpack():
    """PhoneCam.exe runs from a temporary folder, but video apps and adb need their files to stay."""
    os.makedirs(DATA, exist_ok=True)
    for old in glob.glob(os.path.join(DATA, "*.old")):
        try:
            os.remove(old)
        except OSError:  # a video app still uses it
            pass
    source = os.path.join(sys._MEIPASS, "files")
    for name in os.listdir(source):
        new, target = os.path.join(source, name), os.path.join(DATA, name)
        if os.path.exists(target):
            if filecmp.cmp(new, target, shallow=False):
                continue
            os.rename(target, f"{target}.{time.time_ns()}.old")  # works while in use, overwriting does not
        shutil.copyfile(new, target)
    phonecam.FOLDER = DATA
    os.environ["PATH"] += os.pathsep + DATA  # last, so that an installed adb is preferred


def is_newer(latest, current):
    """Compare versions like "1.1" or "v1.10" number by number."""
    a, b = ([int(n) for n in re.findall(r"\d+", version)] for version in (latest, current))
    size = max(len(a), len(b))
    return a + [0] * (size - len(a)) > b + [0] * (size - len(b))


def update():
    """Open the download if GitHub has a newer version with a file for this system. Returns a message for the user."""
    # The packed Python does not know where Linux keeps its certificates.
    certificates = "/etc/ssl/certs/ca-certificates.crt"
    context = ssl.create_default_context(cafile=certificates if os.path.exists(certificates) else None)
    request = urllib.request.Request(RELEASE, headers={"User-Agent": "PhoneCam"})
    try:
        with urllib.request.urlopen(request, timeout=10, context=context) as answer:
            release = json.load(answer)
    except (OSError, ValueError):
        return "Could not check for updates. Is this PC online?"
    latest = release["tag_name"]
    if not is_newer(latest, VERSION) or FILE not in [file["name"] for file in release["assets"]]:
        return f"Version {VERSION} is the newest."
    webbrowser.open(DOWNLOAD)
    return f"Downloading version {latest} in your browser. Close PhoneCam, then open the downloaded file."


class Output:
    """Takes the place of the terminal: phonecam.py prints its state."""

    def __init__(self):
        self.lines = queue.Queue()

    def write(self, text):
        if text.strip() and not re.match(r"Camera \d", text):  # the list of modes is for developers
            self.lines.put(text.strip())

    def flush(self):
        pass


class Window:
    def __init__(self, root, output):
        self.root, self.output = root, output
        self.worker = None
        self.updated = None  # the result of an update check that has just ended
        self.stop = threading.Event()
        try:
            with open(SETTINGS, encoding="utf-8") as file:
                saved = json.load(file)
        except (OSError, ValueError):
            saved = {}
        self.code = tk.StringVar(value=saved.get("code", ""))
        self.link = tk.StringVar(value=saved.get("link", "usb"))
        self.address = tk.StringVar(value=saved.get("address", ""))
        self.version = tk.StringVar(value=f"Version {VERSION}")
        self.status = tk.StringVar(value="Enter the code shown in the PhoneCam app on your phone.")

        root.title("PhoneCam")
        root.resizable(False, False)
        frame = ttk.Frame(root, padding=20)
        frame.grid()
        ttk.Label(frame, text="Code").grid(row=0, column=0, sticky="w", pady=4)
        self.code_box = ttk.Entry(frame, textvariable=self.code, width=24)
        self.code_box.grid(row=0, column=1, columnspan=2, sticky="we", pady=4)
        ttk.Label(frame, text="Connect by").grid(row=1, column=0, sticky="w", pady=4, padx=(0, 16))
        self.usb = ttk.Radiobutton(frame, text="USB cable", variable=self.link, value="usb", command=self.show)
        self.usb.grid(row=1, column=1, sticky="w")
        self.wifi = ttk.Radiobutton(frame, text="Wi-Fi", variable=self.link, value="wifi", command=self.show)
        self.wifi.grid(row=1, column=2, sticky="w")
        ttk.Label(frame, text="Wi-Fi address").grid(row=2, column=0, sticky="w", pady=4)
        self.address_box = ttk.Entry(frame, textvariable=self.address)
        self.address_box.grid(row=2, column=1, columnspan=2, sticky="we", pady=4)
        self.help = ttk.Label(frame, wraplength=root.winfo_fpixels("90m"))
        self.help.grid(row=3, column=0, columnspan=3, sticky="w", pady=12)
        self.button = ttk.Button(frame, command=self.toggle)
        self.button.grid(row=4, column=0, columnspan=3, sticky="we", ipady=4)
        self.bold = font.nametofont("TkDefaultFont").copy()
        self.bold.configure(weight="bold")
        ttk.Label(frame, textvariable=self.status, wraplength=root.winfo_fpixels("90m"), font=self.bold).grid(row=5, column=0, columnspan=3, sticky="w", pady=(12, 0))
        ttk.Label(frame, textvariable=self.version, wraplength=root.winfo_fpixels("55m")).grid(
            row=6, column=0, columnspan=2, sticky="w", pady=(16, 0), padx=(0, 12))
        self.update_button = ttk.Button(frame, text="Check for updates", command=self.update)
        self.update_button.grid(row=6, column=2, sticky="e", pady=(16, 0))
        root.bind("<Return>", lambda event: self.toggle())
        root.protocol("WM_DELETE_WINDOW", self.close)
        self.code_box.focus()
        self.show()
        self.poll()
        if saved:
            self.toggle()

    def show(self):
        running = self.worker is not None
        for widget in (self.code_box, self.usb, self.wifi):
            widget["state"] = "disabled" if running else "normal"
        self.address_box["state"] = "normal" if self.link.get() == "wifi" and not running else "disabled"
        self.help["text"] = HELP[self.link.get()]
        self.button["text"] = "Stop" if running else "Connect"
        self.button["state"] = "disabled" if self.stop.is_set() and running else "normal"

    def toggle(self):
        if self.worker:
            self.stop.set()
            self.status.set("Stopping")
            self.show()
            return
        code, address = self.code.get().replace(" ", ""), self.address.get().strip()
        if not re.fullmatch(r"[0-9]{8}", code):
            self.status.set("Enter the 8 digits shown in the PhoneCam app on your phone.")
            return
        if self.link.get() == "wifi" and not address:
            self.status.set("Enter the Wi-Fi address shown in the PhoneCam app on your phone.")
            return
        os.makedirs(DATA, exist_ok=True)
        with open(SETTINGS, "w", encoding="utf-8") as file:
            json.dump({"code": code, "link": self.link.get(), "address": address}, file)
        args = argparse.Namespace(code=code, wifi=address if self.link.get() == "wifi" else None, height=99999, rotate=0)
        self.stop.clear()
        self.status.set("Connecting")
        self.worker = threading.Thread(target=self.work, args=(args,), daemon=True)
        self.worker.start()
        self.show()

    def update(self):
        self.update_button["state"] = "disabled"

        def check():
            self.updated = update()
        threading.Thread(target=check, daemon=True).start()

    def work(self, args):
        try:
            phonecam.run(args, self.stop)
            print("Stopped.")
        except phonecam.Refused as error:
            print(f"The phone refused: {error}.")
        except (Exception, SystemExit) as error:
            print(error or type(error).__name__)

    def poll(self):
        finished = self.worker and not self.worker.is_alive()
        while not self.output.lines.empty():
            text = self.output.lines.get()
            if not self.stop.is_set() or finished:
                self.status.set(text[0].upper() + text[1:])
        if self.updated:
            self.version.set(self.updated)
            self.updated = None
            self.update_button["state"] = "normal"
        if finished:
            self.worker = None
            self.show()
        self.root.after(100, self.poll)

    def close(self):
        self.stop.set()
        self.root.withdraw()
        if self.worker:
            self.worker.join(3)  # blanks the webcam
        self.root.destroy()


def main():
    if hasattr(sys, "_MEIPASS"):
        if sys.platform == "win32":
            unpack()
        else:  # the system's adb must not load the libraries packed with this app
            os.environ["LD_LIBRARY_PATH"] = os.environ.get("LD_LIBRARY_PATH_ORIG", "")
    if sys.platform == "win32":
        phonecam.ctypes.windll.shcore.SetProcessDpiAwareness(1)  # sharp text on scaled screens
    sys.stdout = Output()
    root = tk.Tk(className="PhoneCam")
    if sys.platform == "linux":
        ttk.Style().theme_use("clam")  # the default there looks like 1995
        root.configure(background=ttk.Style().lookup("TFrame", "background"))
    Window(root, sys.stdout)
    root.mainloop()


if __name__ == "__main__":
    main()
