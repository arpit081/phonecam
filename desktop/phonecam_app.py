"""The PhoneCam window: phonecam.py without the terminal. Built into PhoneCam.exe and PhoneCam.deb, see README."""
import ctypes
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

import customtkinter as ctk
import segno
from PIL import Image, ImageDraw, ImageTk

import phonecam
import sound
from phonecam import DATA

VERSION = "1.2"  # also of PhoneCam.deb; keep it equal to the tag of the release on GitHub
FILE = "PhoneCam.exe" if sys.platform == "win32" else "PhoneCam.deb"
RELEASE = "https://api.github.com/repos/arpit081/phonecam/releases/latest"
DOWNLOAD = f"https://github.com/arpit081/phonecam/releases/latest/download/{FILE}"
SETTINGS = os.path.join(DATA, "settings.json")
WINDOWS = sys.platform == "win32"
CABLE = "https://vb-audio.com/Cable/"

# The look of a camera body: black, off-white engraving, one orange signal lamp. Look.kt has the same colors.
BLACK, BACK, CARD, RAISED, LINE = "#0a0a0b", "#141415", "#19191b", "#29292c", "#303033"
TEXT, SECOND, MUTED, INK, SIGNAL = "#ededed", "#a1a1a6", "#85858b", "#141415", "#ff6b2c"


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


class OnlyOne:
    """Starting PhoneCam again brings back the window that is already there, perhaps hidden in the tray."""

    def __init__(self):
        self.kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        self.kernel32.CreateEventW.restype = ctypes.c_void_p
        self.event = ctypes.c_void_p(self.kernel32.CreateEventW(None, False, False, "Local\\PhoneCamShow"))
        self.first = ctypes.get_last_error() != 183  # ERROR_ALREADY_EXISTS
        if not self.first:
            self.kernel32.SetEvent(self.event)

    def called(self):
        return self.kernel32.WaitForSingleObject(self.event, 0) == 0


def icon(name, color):
    """Line icons on a grid of 18, drawn large and shrunk so that they are smooth."""
    big = Image.new("RGBA", (18 * 8, 18 * 8))
    draw = ImageDraw.Draw(big)

    def line(*points):
        points = [(x * 8, y * 8) for x, y in points]
        draw.line(points, color, 12, "curve")
        for x, y in (points[0], points[-1]):
            draw.ellipse((x - 6, y - 6, x + 6, y + 6), color)
    if name == "freeze":
        line((6, 3.5), (6, 14.5))
        line((12, 3.5), (12, 14.5))
    elif name == "away":  # a cup
        line((3, 7), (3, 12), (3.6, 13.8), (5.2, 14.8), (9.8, 14.8), (11.4, 13.8), (12, 12), (12, 7), (3, 7))
        line((12, 8), (14, 8), (15.3, 9.4), (15, 11), (13.8, 11.8), (12, 11.8))
        line((6, 2.5), (6, 4.2))
        line((9, 2.5), (9, 4.2))
    elif name == "desk":  # a page seen at an angle
        line((5.5, 4), (12.5, 4), (16, 14), (2, 14), (5.5, 4))
        line((6.6, 7.4), (11.4, 7.4))
        line((5.6, 10.6), (12.4, 10.6))
    elif name == "rotate":
        draw.arc((3 * 8 - 6, 3 * 8 - 6, 15 * 8 + 6, 15 * 8 + 6), 0, 290, color, 12)
        line((11.4, 1.8), (11.4, 4.2), (8.8, 4.6))
    return ctk.CTkImage(big.resize((54, 54), Image.Resampling.LANCZOS), size=(18, 18))


class Tool(ctk.CTkButton):
    """A button below the picture that stays lit while its mode is on."""

    def __init__(self, parent, name, text, command):
        self.icons = icon(name, TEXT), icon(name, INK)
        super().__init__(parent, text=text, image=self.icons[0], command=command, height=44, width=0, corner_radius=10,
                         fg_color=CARD, hover_color=RAISED, text_color=TEXT, font=ctk.CTkFont(size=14))

    def light(self, on):
        self.configure(fg_color=TEXT if on else CARD, hover_color="#d6d6d6" if on else RAISED, text_color=INK if on else TEXT,
                       image=self.icons[bool(on)])


def switch_image(on):
    big = Image.new("RGBA", (40 * 8, 24 * 8))
    draw = ImageDraw.Draw(big)
    draw.rounded_rectangle((0, 0, 40 * 8 - 1, 24 * 8 - 1), 12 * 8, TEXT if on else "#3a3a3d")
    x = 28 if on else 12
    draw.ellipse(((x - 9) * 8, 3 * 8, (x + 9) * 8, 21 * 8), INK if on else SECOND)
    return ctk.CTkImage(big.resize((120, 72), Image.Resampling.LANCZOS), size=(40, 24))


class SwitchRow(ctk.CTkFrame):
    """A setting with a line that explains it. A click anywhere on it calls command."""

    def __init__(self, parent, title, command):
        super().__init__(parent, fg_color="transparent", cursor="hand2")
        self.columnconfigure(0, weight=1)
        name = ctk.CTkLabel(self, text=title, text_color=TEXT, font=ctk.CTkFont(size=14), anchor="w", height=20)
        name.grid(row=0, column=0, sticky="we")
        self.note = ctk.CTkLabel(self, text="", font=ctk.CTkFont(size=12), anchor="w", justify="left", height=16, wraplength=196)
        self.note.grid(row=1, column=0, sticky="we")
        self.images = switch_image(False), switch_image(True)
        self.switch = ctk.CTkLabel(self, text="", image=self.images[0], height=24)
        self.switch.grid(row=0, column=1, rowspan=2, padx=(12, 0))
        for part in (self, name, self.note, self.switch):
            part.bind("<Button-1>", lambda event: command())
        self.shown = None

    def show(self, on, note, color=MUTED):
        if (on, note, color) != self.shown:
            self.shown = on, note, color
            self.switch.configure(image=self.images[on])
            self.note.configure(text=note, text_color=color)


class Window:
    PICTURE = phonecam.Studio.PREVIEW
    WHOLE = [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0)]

    def __init__(self, root, output, only=None):
        self.root, self.output, self.only = root, output, only
        self.studio = phonecam.Studio()
        self.stop = threading.Event()
        self.requests = queue.Queue()  # from the tray, which has its own thread
        self.updated = None  # the result of an update check that has just ended
        self.pairing = False  # the QR code covers the picture
        self.dragged = None  # the corner that the mouse holds
        self.area = 0, 0, *self.PICTURE  # where the picture is on the canvas
        self.tray = None
        self.mode = ""  # size and rate of the phone's camera
        self.problem = ""  # why there is no connection
        self.notice, self.notice_end = "", 0  # a message that shows for a while
        self.recording_since = None
        try:
            with open(SETTINGS, encoding="utf-8") as file:
                self.saved = json.load(file)
        except (OSError, ValueError):
            self.saved = {}

        root.title("PhoneCam")
        root.configure(fg_color=BACK)
        root.resizable(False, False)
        folder = os.path.dirname(os.path.abspath(__file__))
        self.icon = Image.open(os.path.join(folder, "icon.png"))
        if WINDOWS:
            root.iconbitmap(os.path.join(folder, "icon.ico"))
            root.after(100, self.color_title_bar)
        else:
            root.iconphoto(True, ImageTk.PhotoImage(self.icon))
        scale = self.canvas_scale = ctk.ScalingTracker.get_window_scaling(root)
        self.lens = ImageTk.PhotoImage(Image.open(os.path.join(folder, "lens.png")).resize((round(184 * scale),) * 2, Image.Resampling.LANCZOS))

        # Left: what the webcam shows and the buttons that change it
        left = ctk.CTkFrame(root, fg_color="transparent")
        left.grid(row=0, column=0, padx=(24, 12), pady=24, sticky="n")
        head = ctk.CTkFrame(left, fg_color="transparent", height=48)
        head.grid(row=0, column=0, sticky="we", pady=(0, 16))
        self.lamp = tk.Canvas(head, width=16 * scale, height=16 * scale, background=BACK, highlightthickness=0)
        self.lamp.grid(row=0, column=0, padx=(0, 10 * scale))
        self.title = ctk.CTkLabel(head, text="", text_color=TEXT, font=ctk.CTkFont(size=22), height=28, anchor="w")
        self.title.grid(row=0, column=1, sticky="w")
        self.detail = ctk.CTkLabel(head, text="", text_color=SECOND, font=ctk.CTkFont(size=13), height=20, anchor="w")
        self.detail.grid(row=1, column=1, sticky="w")

        size = [round(side * scale) for side in self.PICTURE]
        self.canvas = tk.Canvas(left, width=size[0], height=size[1], background=BLACK, highlightthickness=0)
        self.canvas.grid(row=1, column=0)
        self.canvas.bind("<Button-1>", self.grab)
        self.canvas.bind("<B1-Motion>", self.drag)
        self.canvas.bind("<ButtonRelease-1>", self.drop)
        corners = Image.new("L", (size[0] * 2, size[1] * 2), 255)
        ImageDraw.Draw(corners).rounded_rectangle((0, 0, size[0] * 2 - 1, size[1] * 2 - 1), 28 * scale, 0)
        self.corners = Image.new("RGBA", size, BACK)
        self.corners.putalpha(corners.resize(size, Image.Resampling.LANCZOS))
        self.corners = ImageTk.PhotoImage(self.corners)  # lies over the picture to round its corners

        tools = ctk.CTkFrame(left, fg_color="transparent")
        tools.grid(row=2, column=0, sticky="we", pady=(12, 0))
        self.freeze = Tool(tools, "freeze", "Freeze", lambda: self.set_still("freeze"))
        self.away = Tool(tools, "away", "Be right back", lambda: self.set_still("brb"))
        self.desk = Tool(tools, "desk", "Desk mode", self.toggle_desk)
        self.turn = Tool(tools, "rotate", "Rotate", self.rotate)
        self.arrange(self.freeze, self.away, self.desk)

        # Right: the phone and what else it does
        right = ctk.CTkFrame(root, fg_color="transparent")
        right.grid(row=0, column=1, padx=(12, 24), pady=24, sticky="ns")
        right.rowconfigure(3, weight=1)
        phone = self.card(right, 0)
        ctk.CTkLabel(phone, text="Phone", text_color=MUTED, font=ctk.CTkFont(size=12), height=16, anchor="w").grid(sticky="we", padx=16, pady=(16, 0))
        self.phone = ctk.CTkLabel(phone, text="", text_color=TEXT, font=ctk.CTkFont(size=17), height=24, anchor="w")
        self.phone.grid(sticky="we", padx=16, pady=(4, 12))
        self.pair_button = ctk.CTkButton(phone, text="Pair over Wi-Fi", command=self.toggle_pairing, height=40, corner_radius=8,
                                         font=ctk.CTkFont(size=14))
        self.pair_button.grid(sticky="we", padx=16, pady=(0, 16))

        extras = self.card(right, 1)
        self.preview = SwitchRow(extras, "Preview", self.toggle_preview)
        self.microphone = SwitchRow(extras, "Phone microphone", self.toggle_microphone)
        self.record = SwitchRow(extras, "Record on the phone", self.toggle_record)
        for number, row in enumerate((self.preview, self.microphone, self.record)):
            if number:
                tk.Frame(extras, background=LINE, height=1).grid(sticky="we", padx=16 * scale)
            row.grid(sticky="we", padx=16, pady=14)

        self.help = ctk.CTkLabel(right, text="", text_color=SECOND, font=ctk.CTkFont(size=13), anchor="w", justify="left", wraplength=256)
        self.help.grid(row=2, column=0, sticky="we", padx=12)
        self.help_button = ctk.CTkButton(right, text="Get VB-CABLE", command=lambda: webbrowser.open(CABLE), height=36, corner_radius=8,
                                         fg_color=CARD, hover_color=RAISED, text_color=TEXT, font=ctk.CTkFont(size=14))

        foot = ctk.CTkFrame(right, fg_color="transparent")
        foot.grid(row=4, column=0, sticky="we")
        foot.columnconfigure(0, weight=1)
        self.version = ctk.CTkLabel(foot, text=f"Version {VERSION}", text_color=MUTED, font=ctk.CTkFont(size=12), anchor="w", justify="left",
                                    wraplength=256)
        self.version.grid(row=0, column=0, sticky="we", padx=(12, 0))
        self.update_button = ctk.CTkButton(foot, text="Check for updates", command=self.update, width=0, height=32, corner_radius=8,
                                           fg_color="transparent", hover_color=RAISED, text_color=SECOND, font=ctk.CTkFont(size=12))
        self.update_button.grid(row=0, column=1)

        root.protocol("WM_DELETE_WINDOW", self.hide if WINDOWS else root.iconify)
        if WINDOWS:
            self.start_tray()
        self.worker = threading.Thread(target=self.work, daemon=True)
        self.worker.start()
        self.poll()

    def color_title_bar(self):
        """Windows 11 can draw it in the color of the window; older ones ignore this."""
        red, green, blue = bytes.fromhex(BACK[1:])
        color = ctypes.c_int(red | green << 8 | blue << 16)
        window = ctypes.c_void_p(int(self.root.wm_frame(), 16))
        ctypes.windll.dwmapi.DwmSetWindowAttribute(window, 35, ctypes.byref(color), 4)  # DWMWA_CAPTION_COLOR

    @staticmethod
    def arrange(*tools):
        """Equal widths with gaps of 12 between them."""
        for i, tool in enumerate(tools):
            tool.master.columnconfigure(i, weight=1, uniform="tool")
            tool.grid(row=0, column=i, sticky="we", padx=(12 * i // len(tools), 12 * (len(tools) - 1 - i) // len(tools)))

    @staticmethod
    def card(parent, row):
        card = ctk.CTkFrame(parent, fg_color=CARD, corner_radius=14, width=280)
        card.grid(row=row, column=0, sticky="we", pady=(0, 12))
        card.columnconfigure(0, weight=1, minsize=280)
        return card

    def work(self):
        while not self.stop.is_set():  # for example the webcam was taken, or the phone needs an update
            try:
                phonecam.run(self.studio, self.stop)
            except Exception as error:
                print(error or type(error).__name__)
            self.stop.wait(5)

    # Settings

    def explain(self, text="", cable=False):
        self.help.configure(text=text)
        if cable:
            self.help_button.grid(row=3, column=0, sticky="nwe", pady=(8, 0))
        else:
            self.help_button.grid_forget()

    def toggle_preview(self):
        self.save("preview", not self.saved.get("preview", True))

    def save(self, name, value):
        self.saved[name] = value
        os.makedirs(DATA, exist_ok=True)
        with open(SETTINGS, "w", encoding="utf-8") as file:
            json.dump(self.saved, file)

    def toggle_microphone(self):
        old, self.studio.microphone = self.studio.microphone, None
        self.explain()
        if old:
            return old.close()
        try:
            self.studio.microphone = sound.Microphone()
        except sound.Missing as error:
            self.explain(str(error), cable=WINDOWS)
        except Exception as error:  # PortAudio has its own errors
            self.explain(f"The sound does not work: {error}")

    def toggle_record(self):
        self.studio.record = self.studio.phone is not None and not self.studio.record

    def set_still(self, kind):
        self.studio.still = None if self.studio.still == kind else kind
        self.freeze.light(self.studio.still == "freeze")
        self.away.light(self.studio.still == "brb")

    def toggle_desk(self):
        if self.studio.corners:
            self.studio.corners = self.studio.degrees = None
            self.turn.grid_forget()
            self.turn.master.columnconfigure(3, weight=0, uniform="")
            self.arrange(self.freeze, self.away, self.desk)
        else:
            self.studio.degrees = self.studio.turned
            self.studio.corners = list(self.WHOLE)
            self.arrange(self.freeze, self.away, self.desk, self.turn)
            if not self.saved.get("preview", True):
                self.toggle_preview()  # the corners are placed on it
        self.desk.light(self.studio.corners)

    def rotate(self):
        self.studio.degrees = (self.studio.degrees + 90) % 360
        self.studio.corners = list(self.WHOLE)

    # Picture

    def point(self, corner):
        x, y, width, height = self.area
        return (x + corner[0] * width) * self.canvas_scale, (y + corner[1] * height) * self.canvas_scale

    def grab(self, event):
        if self.studio.corners and not self.pairing:
            distances = [abs(event.x - x) + abs(event.y - y) for x, y in map(self.point, self.studio.corners)]
            self.dragged = distances.index(min(distances))
            self.drag(event)

    def drag(self, event):
        if self.dragged is None or not self.studio.corners:
            return
        x, y, width, height = self.area
        corners = list(self.studio.corners)
        corners[self.dragged] = (min(1.0, max(0.0, (event.x / self.canvas_scale - x) / width)),
                                 min(1.0, max(0.0, (event.y / self.canvas_scale - y) / height)))
        self.studio.corners = corners
        self.draw_corners()

    def drop(self, event):
        self.dragged = None

    def draw_corners(self):
        self.canvas.delete("corner")
        if not self.studio.corners or self.pairing:
            return
        points = [self.point(corner) for corner in self.studio.corners]
        self.canvas.create_polygon(points, outline=TEXT, fill="", width=2, tags="corner")
        for x, y in points:
            self.canvas.create_oval(x - 9, y - 9, x + 9, y + 9, fill=TEXT, outline=INK, width=2, tags="corner")

    def put_picture(self, picture):
        width, height = (round(side * self.canvas_scale) for side in picture.size)
        self.shown = ImageTk.PhotoImage(picture.resize((width, height)) if self.canvas_scale != 1 else picture)
        self.area = ((self.PICTURE[0] - picture.width) / 2, (self.PICTURE[1] - picture.height) / 2, *picture.size)
        self.canvas.delete("all")
        self.canvas.create_image(self.area[0] * self.canvas_scale, self.area[1] * self.canvas_scale, image=self.shown, anchor="nw")
        self.canvas.create_image(0, 0, image=self.corners, anchor="nw")
        self.draw_corners()

    def write(self, x, y, text, color, size, **options):
        self.canvas.create_text(x * self.canvas_scale, y * self.canvas_scale, text=text, fill=color,
                                font=("Roboto", -round(size * self.canvas_scale)), **options)

    def put_text(self, text):
        self.canvas.delete("all")
        middle = self.PICTURE[0] / 2
        self.canvas.create_image(middle * self.canvas_scale, 176 * self.canvas_scale, image=self.lens)
        self.write(middle, 304, text, SECOND, 14)
        self.canvas.create_image(0, 0, image=self.corners, anchor="nw")

    def toggle_pairing(self):
        self.pairing = not self.pairing
        self.empty = None
        if not self.pairing:
            return
        scale = self.canvas_scale
        matrix = [[0 if dark else 255 for dark in line] for line in segno.make(phonecam.Pairing.load().code, error="m").matrix_iter(border=0)]
        code = Image.new("L", (len(matrix), len(matrix)))
        code.putdata([dot for line in matrix for dot in line])
        size = round(232 * scale) // len(matrix) * len(matrix)
        paper = Image.new("L", (size + round(48 * scale),) * 2, 255)
        paper.paste(code.resize((size, size), Image.Resampling.NEAREST), (round(24 * scale),) * 2)
        self.code = ImageTk.PhotoImage(paper)
        self.canvas.delete("all")
        self.canvas.create_image(40 * scale, 200 * scale, image=self.code, anchor="w")
        for number, text in enumerate(("Open PhoneCam on the phone", "Tap Pair with a PC over Wi-Fi", "Point the phone at this code"), 1):
            y = 128 + 40 * (number - 1)
            self.write(356, y, str(number), MUTED, 15, anchor="w")
            self.write(380, y, text, TEXT, 15, anchor="w")
        self.write(356, 264, "Both must be on the same network.\nWith a USB cable you don't need the code.", SECOND, 13, anchor="w")
        self.canvas.create_image(0, 0, image=self.corners, anchor="nw")

    # State

    def tell(self):
        """Say in the header what others see right now. The lamp is lit only when they see the live picture, or it is recorded."""
        studio = self.studio
        connected = studio.phone is not None
        try:
            seen = studio.cam is not None and studio.cam.wanted()[2] > 0
        except (OSError, TypeError, ValueError):  # the webcam is just being opened or closed
            seen = False
        if studio.still:
            title, detail = ("Be right back", "The camera and the microphone are paused") if studio.still == "brb" else \
                ("Frozen", "Others see a still picture")
        elif not connected:
            title, detail = "Looking for your phone", self.problem
        elif seen:
            title, detail = "On air", self.mode
        elif studio.record:
            title, detail = "Recording", self.mode
        elif studio.previewing or self.pairing:
            title, detail = "Ready", "Only you see this. Choose PhoneCam as the camera in your video app"
        else:
            title, detail = "Ready", "Choose PhoneCam as the camera in your video app"
        if studio.corners and connected and not studio.still:
            detail = "Drag the four corners onto the corners of your page"
        if time.monotonic() < self.notice_end:
            detail = self.notice
        live = connected and seen and not studio.still or studio.record
        state = title, detail, connected, live
        if state != self.told:
            self.told = state
            self.title.configure(text=title)
            self.detail.configure(text=detail if len(detail) < 96 else detail[:95] + "\u2026")
            self.lamp.delete("all")
            edge = 3 * self.canvas_scale, 3 * self.canvas_scale, 13 * self.canvas_scale, 13 * self.canvas_scale
            self.lamp.create_oval(edge, fill=SIGNAL if live else TEXT if connected else BACK, width=1.5 * self.canvas_scale,
                                  outline=SIGNAL if live else TEXT if connected else MUTED)
            self.phone.configure(text=studio.phone or "Not connected", text_color=TEXT if connected else SECOND)
        look = self.pairing, connected
        if look != self.pair_look:
            self.pair_look = look
            loud = not connected and not self.pairing
            self.pair_button.configure(text="Close" if self.pairing else "Pair another phone" if connected else "Pair over Wi-Fi",
                                       fg_color=TEXT if loud else RAISED, hover_color="#d6d6d6" if loud else "#343437",
                                       text_color=INK if loud else TEXT)

        self.preview.show(self.saved.get("preview", True), "Keeps the phone's camera on")
        self.microphone.show(studio.microphone is not None, f"Shows up as {studio.microphone.name}" if studio.microphone else
                             "Use it instead of the PC's")
        if studio.record and connected:
            self.recording_since = self.recording_since or time.monotonic()
            seconds = int(time.monotonic() - self.recording_since)
            self.record.show(True, f"Recording {seconds // 60}:{seconds % 60:02}", SIGNAL)
        else:
            self.recording_since = None
            self.record.show(False, "Full quality, in Movies/PhoneCam" if connected else "Connect the phone first")

    def read_output(self):
        while not self.output.lines.empty():
            text = self.output.lines.get()
            if text.startswith("Camera on: "):
                size, _, rate, *_ = text[11:].split()
                self.mode = f"{size.replace('x', ' \u00d7 ')}, {rate} fps"
            elif text.endswith(". Retrying."):
                self.problem = text[0].upper() + text[1:-len(". Retrying.")]
            elif not text.startswith(("Phone ready", "Camera off")):  # the header says these already
                self.notice, self.notice_end = text[0].upper() + text[1:], time.monotonic() + 6

    # Tray

    def start_tray(self):
        import pystray
        self.tray = pystray.Icon("PhoneCam", self.icon, "PhoneCam", pystray.Menu(
            pystray.MenuItem("Open PhoneCam", lambda: self.requests.put(self.open), default=True),
            pystray.MenuItem("Quit", lambda: self.requests.put(self.close))))
        self.tray.run_detached()

    def hide(self):
        self.root.withdraw()
        if not self.saved.get("told"):
            self.save("told", True)
            self.tray.notify("It keeps running here, so your webcam still works. Right-click this icon to quit.", "PhoneCam")

    def open(self):
        self.root.deiconify()
        self.root.lift()
        self.root.focus_force()

    def close(self):
        self.stop.set()
        self.root.withdraw()
        if self.tray:
            self.tray.stop()
        self.worker.join(6)  # blanks the webcam, and ends a recording on the phone
        self.root.destroy()

    def update(self):
        self.update_button.configure(state="disabled")

        def check():
            self.updated = update()
        threading.Thread(target=check, daemon=True).start()

    def poll(self):
        while not self.requests.empty():
            request = self.requests.get()
            request()
            if request == self.close:
                return
        if self.only and self.only.called():
            self.open()
        studio = self.studio
        visible = self.root.state() == "normal"
        studio.previewing = visible and self.saved.get("preview", True) and not self.pairing
        self.read_output()
        connected = studio.phone is not None
        if connected and not self.was_connected and self.pairing:
            self.toggle_pairing()
        self.was_connected = connected
        self.tell()
        if visible and not self.pairing:
            picture, studio.preview = studio.preview, None
            if picture is not None:
                self.put_picture(Image.fromarray(picture))
                self.empty = None
                self.picture_time = time.monotonic()
            elif time.monotonic() - self.picture_time > 2 or not connected:
                empty = ("Plug in the phone, or pair it over Wi-Fi" if not connected else
                         "Waiting for the picture" if self.saved.get("preview", True) else "The preview is off")
                if empty != self.empty:
                    self.empty = empty
                    self.put_text(empty)
        if self.updated:
            self.version.configure(text=self.updated)
            self.updated = None
            self.update_button.configure(state="normal")
        self.root.after(50, self.poll)

    was_connected = False
    empty = told = pair_look = None
    picture_time = 0


def main():
    if hasattr(sys, "_MEIPASS"):
        if WINDOWS:
            unpack()
        else:  # the system's adb must not load the libraries packed with this app
            os.environ["LD_LIBRARY_PATH"] = os.environ.get("LD_LIBRARY_PATH_ORIG", "")
    only = OnlyOne() if WINDOWS else None
    if only and not only.first:
        return
    sys.stdout = Output()
    ctk.set_appearance_mode("dark")
    root = ctk.CTk(className="PhoneCam")
    Window(root, sys.stdout, only)
    root.mainloop()


if __name__ == "__main__":
    main()
