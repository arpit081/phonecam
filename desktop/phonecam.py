"""Receive video from the PhoneCam Android app and expose it as a webcam (Windows and Linux)."""
import argparse
import ctypes
import mmap
import os
import shutil
import socket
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

if sys.platform == "win32":
    import winreg
else:
    import pyvirtualcam

PORT = 8474
FOLDER = os.path.dirname(os.path.abspath(__file__))  # where phonecam.dll is
MAX_FRAME = 64 * 1024 * 1024
SETUP_HELP = ("No virtual camera found. Restart the PC, or run: "
              "sudo modprobe v4l2loopback exclusive_caps=1 card_label=PhoneCam")


class Refused(Exception):
    """The phone answered but will not stream; retrying cannot help."""


def adb(*command):
    path = shutil.which("adb") or os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe")
    try:
        result = subprocess.run([path, *command], stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=10,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except FileNotFoundError:
        raise SystemExit("USB mode needs adb (Android platform-tools) on the PATH.")
    except subprocess.TimeoutExpired:
        raise ConnectionError("adb does not answer, replug the USB cable")
    if result.returncode:
        error = result.stderr.strip()
        if "no devices" in error:
            error = "no phone found, plug in the USB cable and turn on USB debugging on the phone"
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


class Phone:
    """One connection to the phone. The protocol is described in StreamService.kt."""
    SILENCE = 10  # seconds without data, while the camera should be on, that mean the connection is dead
    GRACE = 3  # seconds to keep the camera on after the last app stops, as apps often reopen it at once

    def __init__(self, sock, code, height, wake=lambda: None, stop=None):
        self.sock = sock
        self.stop = stop or threading.Event()  # set it to end messages()
        self.wake = wake  # called before the camera is needed
        self.want = (0, 0, 0)
        self.last_data = time.monotonic()
        sock.settimeout(self.SILENCE)
        sock.sendall(f"{code} {height}\n".encode())
        reply = self.read_line().split()
        if not reply:
            raise ConnectionError("no answer, is PhoneCam open on the phone?")
        if reply[0] in ("OK", "OK2"):
            raise Refused("the app on the phone is an older version, install the new one")
        if reply[0] != "OK3":
            raise Refused(" ".join(reply[1:]))
        sock.settimeout(1)

    def read_line(self):
        line = b""
        while not line.endswith(b"\n") and len(line) < 200:
            byte = self.sock.recv(1)
            if not byte:
                break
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

    def follow(self, wanted, on_change, stop):
        """Keep telling the phone what the apps need, until stop is set."""
        last_used = 0
        while not stop.wait(0.05):
            want = wanted()
            if want[2]:
                last_used = time.monotonic()
            elif time.monotonic() - last_used < self.GRACE:
                continue
            if want != self.want:
                turned_on = not self.want[2]
                self.last_data = time.monotonic()
                self.want = want
                on_change(want)
                try:
                    if turned_on:
                        self.wake()
                    self.sock.sendall("{} {} {}\n".format(*want).encode())
                except OSError:
                    return  # the reading side reports it


def rotated(plane, rotate):
    view = np.rot90(plane, -rotate // 90)  # np.rot90 turns counterclockwise
    out = np.empty(view.shape, view.dtype)
    # Copying in blocks suits the CPU cache: 11 instead of 19 ms for a 12-megapixel frame.
    for y in range(0, view.shape[0], 256):
        for x in range(0, view.shape[1], 256):
            out[y:y + 256, x:x + 256] = view[y:y + 256, x:x + 256]
    return out


def to_nv12(frame, rotate):
    image = frame.to_ndarray(format="nv12")
    if not rotate:
        return image
    luma = rotated(image[:frame.height], rotate)
    chroma = rotated(image[frame.height:].view(np.uint16), rotate)  # each U and V pair moves as one
    return np.concatenate([luma, chroma.view(np.uint8).reshape(-1, luma.shape[1])])


def fit(image, width, height):
    """Scale the whole NV12 picture into width x height with black bars; never crops."""
    h, w = image.shape[0] * 2 // 3, image.shape[1]
    if (w, h) == (width, height):
        return image
    scale = min(width / w, height / h)
    w, h = int(w * scale) & ~1, int(h * scale) & ~1
    small = av.VideoFrame.from_ndarray(image, format="nv12").reformat(w, h, interpolation="AREA").to_ndarray()
    x, y = (width - w) // 2 & ~1, (height - h) // 2 & ~1
    out = np.full((height * 3 // 2, width), 128, np.uint8)
    out[:height] = 16
    out[y:y + h, x:x + w] = small[:h]
    out[height + y // 2:height + (y + h) // 2, x:x + w] = small[h:]
    return out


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


def stream(phone, cam, rotate):
    """Show the phone's picture on the webcam until the phone disconnects."""
    lock = threading.Lock()
    stop = threading.Event()

    def on_change(want):
        if not want[2]:
            with lock:
                cam.blank()  # the next app must not start with an old picture
            print("Camera off, no app is using the webcam")

    def show(frame, degrees):
        image = to_nv12(frame, degrees)
        with lock:
            if phone.want[2]:
                cam.send(image)

    follower = threading.Thread(target=phone.follow, args=(cam.wanted, on_change, stop))
    follower.start()
    decoder = None
    # Decoding and showing overlap; one after the other is too slow for 4K at 120 fps.
    with ThreadPoolExecutor(1) as shower:
        pending = deque()
        try:
            for kind, data in phone.messages():
                if kind < 4:
                    for frame in decoder.decode(av.Packet(data)):
                        pending.append(shower.submit(show, frame, (kind * 90 + rotate) % 360))
                        if len(pending) > 2:
                            pending.popleft().result()
                elif kind == ord("O"):
                    cam.offer(*map(int, data.split()))
                    print("Phone ready, up to {}x{} at {} fps. Choose PhoneCam as the camera in your video app.".format(*map(int, data.split())))
                elif kind == ord("F"):
                    codec, width, height, fps = data.decode().split()
                    if codec not in ("hevc", "h264"):
                        raise ConnectionError(f"unknown codec {codec}")
                    decoder = create_decoder(codec)
                    print(f"Camera on: {width}x{height} at {fps} fps, {codec}")
                elif kind == ord("R"):
                    print(data.decode(errors="replace"))
                elif kind == ord("E"):
                    raise ConnectionError(f"phone: {data.decode(errors='replace')}")
        finally:
            stop.set()
            follower.join()


def connect(address):
    try:
        return socket.create_connection((address, PORT), timeout=10)
    except OSError:
        raise ConnectionError(f"no answer from {address}, is PhoneCam open on the phone and on the same network?")


def run(args, stop):
    cam = WindowsCamera() if sys.platform == "win32" else LinuxCamera()
    try:
        while not stop.is_set():
            try:
                if not args.wifi:
                    adb("forward", f"tcp:{PORT}", f"tcp:{PORT}")
                    wake_app()
                with connect(args.wifi or "127.0.0.1") as sock:
                    sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    phone = Phone(sock, args.code, args.height, (lambda: None) if args.wifi else wake_app, stop)
                    stream(phone, cam, args.rotate)
            except (OSError, av.FFmpegError) as error:
                cam.blank()  # the phone stopped; do not freeze on the last picture
                if not stop.is_set():
                    print(f"{error}. Retrying.")
                    stop.wait(2)
    finally:
        cam.close()  # also on Ctrl+C


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("code", help="the code shown in the phone app")
    parser.add_argument("--wifi", metavar="ADDRESS", help="phone address shown in the app; without it USB is used")
    parser.add_argument("--height", type=int, default=99999, metavar="PIXELS",
                        help="limit the picture height (still the whole sensor), e.g. 1440; default: the most the phone can do")
    parser.add_argument("--rotate", type=int, default=0, choices=(0, 90, 180, 270), help="turn the picture further clockwise")
    try:
        run(parser.parse_args(), threading.Event())
    except Refused as error:
        raise SystemExit(f"The phone refused: {error}")
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
