"""Receive video from the PhoneCam Android app and expose it as a webcam (Windows and Linux)."""
import argparse
import base64
import ctypes
import hashlib
import hmac
import mmap
import os
import secrets
import select
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
from collections import deque
from concurrent.futures import ThreadPoolExecutor

import av
import numpy as np
from av.codec.hwaccel import HWAccel

import sound
from picture import be_right_back, fit, preview, size_of, straighten, to_nv12

if sys.platform == "win32":
    import winreg
else:
    import pyvirtualcam

PORT = 8474
DATA = os.path.join(os.environ.get("LOCALAPPDATA") or os.path.expanduser("~/.config"), "PhoneCam")
FOLDER = os.path.dirname(os.path.abspath(__file__))  # where phonecam.dll is
MAX_FRAME = 64 * 1024 * 1024
SETUP_HELP = ("No virtual camera found. Restart the PC, or run: "
              "sudo modprobe v4l2loopback exclusive_caps=1 card_label=PhoneCam")


class Refused(Exception):
    """The phone answered but will not stream; retrying cannot help."""


class NotPaired(Exception):
    """The phone does not know this PC."""


def adb(*command):
    path = shutil.which("adb") or os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe")
    try:
        result = subprocess.run([path, *command], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=10,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except FileNotFoundError:
        raise ConnectionError("USB needs adb (Android platform-tools)")
    except subprocess.TimeoutExpired:
        raise ConnectionError("adb does not answer, replug the USB cable")
    if result.returncode:
        error = result.stderr.strip()
        if "no devices" in error:
            error = "no phone found, pair it over Wi-Fi, or plug in the USB cable and turn on USB debugging"
        elif "unauthorized" in error:
            error = "unlock the phone and allow USB debugging"
        raise ConnectionError(error)


def wake_app():
    """Some phones pause the app soon after the screen turns off, and USB data does not wake it, but this does.
    The screen stays off. Does nothing with the screen on, or after Stop was tapped."""
    adb("shell", "if ! dumpsys power | grep mWakefulness=Awake >/dev/null && "
                 "dumpsys activity services com.phonecam | grep StreamService >/dev/null; "
                 "then am start -n com.phonecam/.MainActivity; fi")


def create_decoder(codec):
    for device in ("d3d11va", "vaapi", "cuda"):
        try:
            hwaccel = HWAccel(device)
            hwaccel.create(av.Codec(codec, "r"))
            return av.CodecContext.create(codec, "r", hwaccel=hwaccel)
        except Exception:  # not available on this machine, try the next one
            continue
    decoder = av.CodecContext.create(codec, "r")
    decoder.thread_type = "AUTO"
    decoder.thread_count = 4  # each extra thread delays the picture by one frame
    return decoder


class Pairing:
    """A secret that this PC shares with its phones, by QR code or over USB. Pairing.kt has the other side."""

    def __init__(self, secret):
        self.secret = secret
        self.id = hashlib.sha256(secret).hexdigest()[:16]
        self.code = "phonecam:1:" + base64.urlsafe_b64encode(secret).decode().rstrip("=")

    @classmethod
    def load(cls):
        path = os.path.join(DATA, "secret")
        try:
            with open(path, "rb") as file:
                secret = file.read()
            if len(secret) == 32:
                return cls(secret)
        except FileNotFoundError:
            pass
        os.makedirs(DATA, exist_ok=True)
        secret = secrets.token_bytes(32)
        with open(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "wb") as file:
            file.write(secret)
        return cls(secret)

    def proof(self, side, certificate):
        return hmac.new(self.secret, side.encode() + hashlib.sha256(certificate).digest(), "sha256").hexdigest()

    def find(self):
        """Ask every address in the local networks for the phone, as routers often block broadcasts to sleeping phones."""
        try:
            own = {address[4][0] for address in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)}
        except OSError:  # the PC does not know its own name
            own = set()
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            try:
                sock.connect(("192.0.2.1", 9))  # sends nothing, but shows which address leads out
                own.add(sock.getsockname()[0])
            except OSError:  # no network
                pass
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.settimeout(0.1)
            deadline = time.monotonic() + 2
            for _ in range(2):  # the first packet may only wake the phone
                # shortcut: networks larger than 254 addresses are searched only around this PC, use --wifi there
                for prefix in {address.rpartition(".")[0] for address in own if not address.startswith("127.")}:
                    for host in range(1, 255):
                        try:
                            sock.sendto(f"PHONECAM? {self.id}".encode(), (f"{prefix}.{host}", PORT))
                        except OSError:
                            continue
                while time.monotonic() < deadline - 1:
                    try:
                        answer, address = sock.recvfrom(64)
                    except OSError:  # nothing yet, or Windows reports that an address has no phone
                        continue
                    if answer == f"PHONECAM! {self.id}".encode():
                        return address[0]
                deadline += 1
        return None


class SecureSocket:
    """An encrypted connection that one thread can read while another writes, which Python's own does not allow."""

    def __init__(self, sock):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE  # the pairing proves who it is
        self.sock = context.wrap_socket(sock)
        self.certificate = self.sock.getpeercert(True)
        self.sock.setblocking(False)
        self.lock = threading.Lock()

    def recv_into(self, view, timeout=1):
        while True:
            with self.lock:
                try:
                    return self.sock.recv_into(view)
                except ssl.SSLWantReadError:
                    pass
            if not select.select([self.sock], [], [], timeout)[0]:
                raise TimeoutError

    def sendall(self, data):
        while data:
            with self.lock:
                try:
                    data = data[self.sock.send(data):]
                    continue
                except (ssl.SSLWantWriteError, ssl.SSLWantReadError):
                    pass
            if not select.select([], [self.sock], [], 10)[1]:
                raise ConnectionError("phone stopped answering")

    def close(self):
        self.sock.close()


class Phone:
    """One connection to the phone. The protocol is described in StreamService.kt."""
    SILENCE = 10  # seconds without data, while the camera should be on, that mean the connection is dead
    GRACE = 3  # seconds to keep the camera on after the last app stops, as apps often reopen it at once

    def __init__(self, sock, pairing, height, wake=lambda: None, stop=None):
        self.wake = wake  # called before the camera is needed
        self.stop = stop or threading.Event()  # set it to end messages()
        self.want = (0, 0, 0)
        self.switches = {"mic": False, "rec": False}
        self.last_data = time.monotonic()
        try:
            self.sock = SecureSocket(sock)
            self.send(f"PC4 {pairing.id} {pairing.proof('pc', self.sock.certificate)} {height}")
            reply = self.read_line().split(" ", 2)
        except ssl.SSLError as error:
            if "WRONG_VERSION" in str(error):
                raise Refused("The app on the phone is an older version, install the new one")
            raise ConnectionError("no answer, is PhoneCam open on the phone?")
        except (ConnectionResetError, ConnectionAbortedError, TimeoutError):
            raise ConnectionError("no answer, is PhoneCam open on the phone?")
        if reply[0] == "ERR":
            raise NotPaired
        if reply[0] != "OK4":
            raise ConnectionError("no answer, is PhoneCam open on the phone?")
        if not hmac.compare_digest(reply[1], pairing.proof("phone", self.sock.certificate)):
            raise ConnectionError("this is not the paired phone")
        self.name = reply[2]

    def send(self, line):
        self.sock.sendall(line.encode() + b"\n")

    def read_line(self):
        line, byte = b"", bytearray(1)
        while len(line) < 200 and self.sock.recv_into(byte, 10) and byte != b"\n":
            line += byte
        return line.decode(errors="replace")

    def read(self, size):
        data = bytearray(size)
        view = memoryview(data)
        while view:
            try:
                count = self.sock.recv_into(view)
            except TimeoutError:
                if self.stop.is_set():
                    raise ConnectionError("stopped")
                if self.want[2] and time.monotonic() - self.last_data > self.SILENCE:
                    raise ConnectionError("phone stopped answering")
                continue
            if not count:
                raise ConnectionError("phone disconnected")
            self.last_data = time.monotonic()
            view = view[count:]
        return bytes(data)

    def messages(self):
        """Yield (type, data) until stop is set or the phone disconnects."""
        while not self.stop.is_set():
            header = self.read(5)
            size = int.from_bytes(header[:4], "big")
            if size > MAX_FRAME:
                raise ConnectionError("bad data from phone")
            yield header[4], self.read(size)

    def follow(self, studio, stop):
        """Keep telling the phone what is needed, until stop is set."""
        last_used = 0
        try:
            while not stop.wait(0.05):
                for name, on in (("mic", studio.microphone is not None), ("rec", studio.record)):
                    if self.switches[name] != on:
                        self.switches[name] = on
                        self.wake()
                        self.send(f"{name} {int(on)}")
                want = studio.wanted()
                if want[2]:
                    last_used = time.monotonic()
                elif time.monotonic() - last_used < self.GRACE:
                    continue
                if want != self.want:
                    turned_on = not self.want[2]
                    self.last_data = time.monotonic()
                    self.want = want
                    if turned_on:
                        self.wake()
                    self.send("{} {} {}".format(*want))
                    if not want[2]:
                        studio.blank()  # the next app must not start with an old picture
                        print("Camera off, no app is using the webcam")
        except OSError:
            pass  # the reading side reports it


class Studio:
    """Decides what the webcam shows. The window changes the settings while run() works."""
    PREVIEW = 640, 400

    def __init__(self):
        self.cam = None
        self.lock = threading.Lock()
        self.still = None  # "freeze" or "brb": show a still picture; the phone's camera rests meanwhile
        self.corners = None  # desk mode: the four corners of the page, see straighten()
        self.degrees = None  # desk mode: fixed rotation, as a phone that looks down cannot tell which way is up
        self.previewing = False  # needs the camera too
        self.preview = None  # the latest small picture for the window
        self.microphone = None
        self.record = False
        self.phone = None  # name of the connected phone
        self.turned = 0  # the rotation of the latest picture
        self.last = None
        self.preview_time = 0

    def wanted(self):
        if self.still:
            return 0, 0, 0
        width, height, fps = self.cam.wanted()
        if self.corners:  # only a part is shown, so film it larger
            width, height = width * 2, height * 2
        return (max(width, 640), max(height, 480), max(fps, 30)) if self.previewing else (width, height, fps)

    def show(self, frame, degrees):
        if self.still:
            return
        self.turned = degrees
        whole = image = to_nv12(frame, degrees if self.degrees is None else self.degrees)
        if self.corners:
            width, height, _ = self.cam.wanted()
            image = straighten(image, self.corners, *((width, height) if width else (1280, 720)))
        with self.lock:
            if not self.still:
                self.cam.send(image)
                self.last = image
        self.show_preview(whole)  # not straightened, to place the corners

    def show_preview(self, image):
        if self.previewing and time.monotonic() - self.preview_time > 0.06:
            self.preview_time = time.monotonic()
            self.preview = preview(image, *self.PREVIEW)

    def keep_still(self, stop):
        """Repeat the still picture, because apps on Linux need new ones to see anything."""
        shown = None
        while not stop.wait(0.2):
            still = self.still
            if still != shown and still:
                width, height = size_of(self.last) if self.last is not None else (1280, 720)
                image = be_right_back(width, height) if still == "brb" or self.last is None else self.last
            shown = still
            if still:
                with self.lock:
                    self.cam.send(image)
                self.show_preview(image)

    def hear(self, data):
        microphone = self.microphone
        if microphone and self.still != "brb":
            microphone.write(data)

    def blank(self):
        with self.lock:
            if not self.still:
                self.cam.blank()
                self.last = self.preview = None


class WindowsCamera:
    """Our own camera, phonecam.dll (vcam.cpp). Apps load it and it reads the picture from shared memory."""
    device = "PhoneCam"
    CLSID = "{6B1E4C52-93D7-4F0A-8E21-5A7C0D94B3E6}"
    VIDEO_INPUTS = "{860BB310-5D01-11D0-BD3B-00A0C911CE86}"
    # Keep in step with struct Header in vcam.cpp.
    SHARED_SIZE, HEADER_SIZE = 64 << 20, 4096

    READERS, READER_SIZE = 16, 20

    def __init__(self):
        # Two would take turns stealing the phone from each other.
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        self.mutex = ctypes.c_void_p(kernel32.CreateMutexW(None, False, "Local\\PhoneCamRunning"))
        if ctypes.get_last_error() == 183:  # ERROR_ALREADY_EXISTS
            kernel32.CloseHandle(self.mutex)
            raise SystemExit("PhoneCam is already running on this PC.")
        self.register()
        self.shared = mmap.mmap(-1, self.SHARED_SIZE, tagname="Local\\PhoneCam")
        # An app may still hold the previous memory open, so continue its counters.
        self.slot, self.sequence = struct.unpack_from("<ii", self.shared, 8)
        self.slot &= 1

    def offer(self, width, height, fps):
        struct.pack_into("<iii", self.shared, 16, width, height, fps)

    def wanted(self):
        """The largest width, height and rate that apps show right now; zeros if none does."""
        readers = [struct.unpack_from("<iIiii", self.shared, 64 + i * self.READER_SIZE) for i in range(self.READERS)]
        now = ctypes.windll.kernel32.GetTickCount() & 0xFFFFFFFF
        active = [size for owner, tick, *size in readers if owner and (now - tick) & 0xFFFFFFFF < 1500]
        return tuple(max(values) for values in zip(*active)) if active else (0, 0, 0)

    @classmethod
    def register(cls):
        """List the camera for this Windows user; needs no administrator rights."""
        dll = os.path.join(FOLDER, "phonecam.dll")
        if not os.path.exists(dll):
            raise SystemExit(f"{dll} is missing.")
        for key, values in {
            cls.CLSID: {"": "PhoneCam"},
            rf"{cls.CLSID}\InprocServer32": {"": dll, "ThreadingModel": "Both"},
            rf"{cls.VIDEO_INPUTS}\Instance\{cls.CLSID}": {"FriendlyName": "PhoneCam", "CLSID": cls.CLSID},
        }.items():
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, rf"Software\Classes\CLSID\{key}") as handle:
                for name, value in values.items():
                    winreg.SetValueEx(handle, name, 0, winreg.REG_SZ, value)

    def send(self, image):
        height, width = image.shape[0] * 2 // 3, image.shape[1]
        if self.HEADER_SIZE + 2 * image.size > self.SHARED_SIZE:
            raise SystemExit(f"{width}x{height} is too large for the virtual camera, use --height 3000")
        self.slot = 1 - self.slot  # write the picture apps are not reading, then point them to it
        start = self.HEADER_SIZE + self.slot * image.size
        np.frombuffer(self.shared, np.uint8, image.size, start)[:] = image.reshape(-1)
        self.sequence = self.sequence % 0x7FFFFFFF + 1
        struct.pack_into("<iiii", self.shared, 0, width, height, self.slot, self.sequence)

    def blank(self):
        struct.pack_into("<ii", self.shared, 0, 0, 0)  # phonecam.dll shows black for size 0

    def close(self):
        self.blank()
        self.shared.close()
        ctypes.windll.kernel32.CloseHandle(self.mutex)


class LinuxCamera:
    """v4l2loopback cannot change size while an app uses it, so every picture is fitted into the first landscape size.
    It does not tell whether an app uses it, so look for programs that have it open."""
    device = None
    camera = None
    used = False
    checked = 0

    def offer(self, width, height, fps):
        if self.camera:
            return
        try:
            self.camera = pyvirtualcam.Camera(width, height, fps, fmt=pyvirtualcam.PixelFormat.NV12)
        except RuntimeError as error:
            raise SystemExit(f"{SETUP_HELP}\n\n{error}")
        self.device = self.camera.device
        self.blank()  # apps list the camera only after its first picture

    def in_use(self):
        """Whether another program of this user has the camera open."""
        for process in os.listdir("/proc"):
            if not process.isdigit() or int(process) == os.getpid():
                continue
            try:
                for file in os.scandir(f"/proc/{process}/fd"):
                    if os.readlink(file.path) == self.device:
                        return True
            except OSError:  # it just ended, or belongs to another user
                continue
        return False

    def wanted(self):
        if not self.camera:
            return 0, 0, 0
        if time.monotonic() - self.checked > 1:  # looking through all programs takes a few milliseconds
            self.used = self.in_use()
            self.checked = time.monotonic()
        return (self.camera.width, self.camera.height, int(self.camera.fps)) if self.used else (0, 0, 0)

    def send(self, image):
        self.camera.send(fit(image, self.camera.width, self.camera.height))

    def blank(self):
        if self.camera:
            self.send(np.array([[16, 16], [16, 16], [128, 128]], np.uint8))

    def close(self):
        self.blank()
        if self.camera:
            self.camera.close()


def stream(phone, studio):
    """Show the phone's picture on the webcam until the phone disconnects."""
    stop = threading.Event()
    follower = threading.Thread(target=phone.follow, args=(studio, stop))
    follower.start()
    decoder = None
    # Decoding and showing overlap; one after the other is too slow for 4K at 120 fps.
    with ThreadPoolExecutor(1) as shower:
        pending = deque()
        try:
            for kind, data in phone.messages():
                if kind < 4:
                    for frame in decoder.decode(av.Packet(data)):
                        pending.append(shower.submit(studio.show, frame, kind * 90))
                        if len(pending) > 2:
                            pending.popleft().result()
                elif kind == ord("A"):
                    studio.hear(data)
                elif kind == ord("O"):
                    studio.cam.offer(*map(int, data.split()))
                    print("Phone ready, up to {}x{} at {} fps. Choose PhoneCam as the camera in your video app.".format(*map(int, data.split())))
                elif kind == ord("F"):
                    codec, width, height, fps = data.decode().split()
                    if codec not in ("hevc", "h264"):
                        raise ConnectionError(f"unknown codec {codec}")
                    decoder = create_decoder(codec)
                    print(f"Camera on: {width}x{height} at {fps} fps, {codec}")
                elif kind == ord("S"):
                    studio.record = phone.switches["rec"] = data == b"1"
                elif kind in (ord("R"), ord("N")):
                    print(data.decode(errors="replace"))
                elif kind == ord("E"):
                    raise ConnectionError(f"phone: {data.decode(errors='replace')}")
        finally:
            stop.set()
            follower.join()


def dial(address, *phone):
    try:
        sock = socket.create_connection((address, PORT), timeout=5)
    except OSError:
        raise ConnectionError(f"no answer from {address}, is PhoneCam open on the phone?")
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        return Phone(sock, *phone)
    except BaseException:
        sock.close()
        raise


def connect(pairing, height, stop, wifi=None):
    """Use USB if a phone is plugged in, otherwise look for it on the network."""
    problem = None
    if not wifi:
        try:
            adb("forward", f"tcp:{PORT}", f"tcp:{PORT}")
            wake_app()
            try:
                return dial("127.0.0.1", pairing, height, wake_app, stop)
            except NotPaired:  # whoever may use adb controls the phone anyway
                adb("shell", f"am broadcast -n com.phonecam/.PairReceiver --es code {pairing.code}")
                return dial("127.0.0.1", pairing, height, wake_app, stop)
        except NotPaired:
            problem = ConnectionError("the phone did not accept this PC, update the app on the phone")
        except ConnectionError as error:
            problem = error
    address = wifi or pairing.find()
    if not address:
        raise problem
    try:
        return dial(address, pairing, height, lambda: None, stop)
    except NotPaired:
        raise ConnectionError("this phone is not paired with this PC")


def run(studio, stop, wifi=None, height=99999):
    studio.cam = WindowsCamera() if sys.platform == "win32" else LinuxCamera()
    keeper = threading.Thread(target=studio.keep_still, args=(stop,), daemon=True)
    keeper.start()
    try:
        pairing = Pairing.load()
        while not stop.is_set():
            try:
                phone = connect(pairing, height, stop, wifi)
                try:
                    studio.phone = phone.name
                    stream(phone, studio)
                finally:
                    studio.phone = None
                    phone.sock.close()
            except (OSError, av.FFmpegError) as error:
                studio.record = False
                studio.blank()  # the phone stopped; do not freeze on the last picture
                if not stop.is_set():
                    print(f"{error}. Retrying.")
                    stop.wait(2)
    finally:
        stop.set()
        keeper.join()
        if studio.microphone:
            studio.microphone.close()
            studio.microphone = None
        studio.cam.close()  # also on Ctrl+C


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pair", action="store_true", help="show the QR code that pairs a phone over Wi-Fi")
    parser.add_argument("--wifi", metavar="ADDRESS", help="use the phone at this address; without it the phone is found by itself")
    parser.add_argument("--height", type=int, default=99999, metavar="PIXELS",
                        help="limit the picture height (still the whole sensor), e.g. 1440; default: the most the phone can do")
    parser.add_argument("--microphone", action="store_true", help="also use the phone's microphone")
    args = parser.parse_args()
    if args.pair:
        import segno
        segno.make(Pairing.load().code, error="m").terminal(compact=True)
    studio = Studio()
    try:
        if args.microphone:
            studio.microphone = sound.Microphone()
            print(f"Choose {studio.microphone.name} as the microphone in your video app.")
        run(studio, threading.Event(), args.wifi, args.height)
    except (Refused, sound.Missing) as error:
        raise SystemExit(str(error))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
