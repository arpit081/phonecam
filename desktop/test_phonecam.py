"""Run with: python test_phonecam.py"""
import os
import socket
import shutil
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from fractions import Fraction

import av
import numpy as np

import phonecam
import phonecam_app
import picture


def encoded_frames():
    encoder = av.CodecContext.create("libx264", "w")
    encoder.width, encoder.height, encoder.pix_fmt = 320, 240, "yuv420p"
    encoder.time_base = Fraction(1, 30)
    encoder.options = {"tune": "zerolatency"}
    # Bright top-left quarter, dark elsewhere: shows both decoding and rotation.
    image = np.zeros((240, 320, 3), np.uint8)
    image[:120, :160] = 255
    packets = []
    for pts in range(5):
        frame = av.VideoFrame.from_ndarray(image, format="rgb24")
        frame.pts = pts
        packets += encoder.encode(frame)
    return [bytes(p) for p in packets]


def message(kind, data):
    return len(data).to_bytes(4, "big") + bytes([kind]) + data


class FakeCamera:
    """Stands in for the webcam; an app opens it as soon as the phone offers a picture."""

    def __init__(self):
        self.offered, self.images, self.blanks, self.want = None, [], 0, (0, 0, 0)

    def offer(self, *size):
        self.offered = size
        self.want = (320, 240, 30)

    def wanted(self):
        return self.want

    def send(self, image):
        self.images.append(image)

    def blank(self):
        self.blanks += 1


PAIRING = phonecam.Pairing(bytes(range(32)))
assert PAIRING.code == "phonecam:1:AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
# PairingTest.kt checks the same values: both sides must agree.
assert PAIRING.id == "630dcd2966c43366"
assert PAIRING.proof("pc", b"certificate") == "204cf0018f7c38db58b5f6cc30c8e94c88df4cc05af2ded28d06a2288fc66e18"

folder = tempfile.mkdtemp()
subprocess.run([shutil.which("openssl") or r"C:\Program Files\Git\usr\bin\openssl.exe", "req", "-x509", "-newkey", "ec", "-pkeyopt",
                "ec_paramgen_curve:prime256v1", "-nodes", "-subj", "/CN=phone", "-keyout", f"{folder}/key", "-out", f"{folder}/cert"],
               check=True, capture_output=True)
with open(f"{folder}/cert") as file:
    CERTIFICATE = ssl.PEM_cert_to_DER_cert(file.read())


def connect(answer=None):
    """A PC and a stand-in phone, connected and encrypted. answer(request) is what the phone replies."""
    pc, plain = socket.socketpair()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(f"{folder}/cert", f"{folder}/key")
    phone = []

    def phone_side():
        phone.append(context.wrap_socket(plain, server_side=True))
        phone[0].settimeout(5)
        request = phone[0].recv(300).decode()
        assert request == f"PC4 {PAIRING.id} {PAIRING.proof('pc', CERTIFICATE)} 1440\n", request
        phone[0].sendall((answer or f"OK4 {PAIRING.proof('phone', CERTIFICATE)} Test phone\n").encode())
    thread = threading.Thread(target=phone_side)
    thread.start()
    try:
        return pc, phonecam.Phone(pc, PAIRING, 1440), thread, phone
    except BaseException:
        thread.join()
        raise


def failure(answer):
    try:
        connect(answer)
    except Exception as error:
        return type(error)


def bright_corner(image):
    height, width = image.shape[0] * 2 // 3, image.shape[1]
    y = image[:height]
    corners = {"tl": y[10, 10], "tr": y[10, width - 10], "bl": y[height - 10, 10], "br": y[height - 10, width - 10]}
    assert sum(v > 200 for v in corners.values()) == 1, corners
    return (width, height), max(corners, key=corners.get)


packets = encoded_frames()
decoder = phonecam.create_decoder("h264")
frames = [frame for packet in packets for frame in decoder.decode(av.Packet(packet))]
assert len(frames) == 5
assert bright_corner(picture.to_nv12(frames[0], 0)) == ((320, 240), "tl")
assert bright_corner(picture.to_nv12(frames[0], 90)) == ((240, 320), "tr")
assert bright_corner(picture.to_nv12(frames[0], 180)) == ((320, 240), "br")
assert bright_corner(picture.to_nv12(frames[0], 270)) == ((240, 320), "bl")

# A whole session: the camera turns on only when an app needs it, survives a camera switch, and turns off again.
pc, connection, thread, phones = connect()
thread.join()
phone = phones[0]
assert connection.name == "Test phone"
studio = phonecam.Studio()
studio.cam = camera = FakeCamera()
errors, wakes, heard = [], [], []


class FakeMicrophone:
    write = heard.append


def pc_side():
    try:
        phonecam.stream(connection, studio)
    except ConnectionError as error:
        errors.append(str(error))


connection.GRACE = 0.2
connection.wake = lambda: wakes.append(connection.want)
receiver = threading.Thread(target=pc_side)
receiver.start()
phone.sendall(message(ord("O"), b"320 240 30"))
assert phone.recv(100) == b"320 240 30\n"
for _ in range(2):  # the second round is a camera switch
    phone.sendall(message(ord("F"), b"h264 320 240 30") + b"".join(message(1, p) for p in packets))
deadline = time.time() + 5
while len(camera.images) < 10 and time.time() < deadline:
    time.sleep(0.01)
assert len(camera.images) == 10 and bright_corner(camera.images[9]) == ((240, 320), "tr")
assert camera.offered == (320, 240, 30)
studio.microphone = FakeMicrophone
assert phone.recv(100) == b"mic 1\n"
phone.sendall(message(ord("A"), b"sound"))
studio.record = True
assert phone.recv(100) == b"rec 1\n"
phone.sendall(message(ord("S"), b"0"))  # this phone cannot record
time.sleep(0.3)
assert not studio.record and heard == [b"sound"]
studio.still = "brb"  # the phone's camera rests, and nobody hears you
phone.sendall(message(ord("A"), b"secret"))
assert phone.recv(100) == b"0 0 0\n"
phone.sendall(b"".join(message(1, p) for p in packets))  # were still on their way
time.sleep(0.2)
assert len(camera.images) == 10 and camera.blanks == 0 and heard == [b"sound"]
studio.still = None
assert phone.recv(100) == b"320 240 30\n"
camera.want = (0, 0, 0)
assert phone.recv(100) == b"0 0 0\n"
time.sleep(0.1)
assert camera.blanks == 1
assert wakes.count((320, 240, 30)) == 4, wakes  # camera on twice, microphone, recording; not when it turns off
phone.sendall(message(ord("E"), b"camera error 4"))
receiver.join(5)
assert errors == ["phone: camera error 4"]
pc.close()
phone.close()

# Still pictures, also without a phone.
studio.still, stop = "brb", threading.Event()
studio.last, studio.previewing = None, True
keeper = threading.Thread(target=studio.keep_still, args=(stop,))
keeper.start()
time.sleep(0.7)
stop.set()
keeper.join()
assert camera.images[-1].shape == (1080, 1280) and camera.images[-1][:720].max() > 200 and studio.preview.shape == (360, 640, 3)

# Desk mode: a page seen at an angle becomes a full rectangle, in the right colours.
page = np.zeros((480, 640, 3), np.uint8)
corners = [(0.25, 0.2), (0.75, 0.2), (0.95, 0.9), (0.05, 0.9)]
for y in range(96, 432):
    edge = (y - 96) / 336 * 0.2
    page[y, int((0.25 - edge) * 640):int((0.75 + edge) * 640)] = (255, 0, 0) if y < 200 else (0, 0, 255)
flat = picture.straighten(av.VideoFrame.from_ndarray(page, format="rgb24").reformat(format="nv12").to_ndarray(), corners, 1280, 720)
width, height = picture.size_of(flat)
assert width <= 1280 and height <= 720 and max(width / 1280, height / 720) > 0.99
colours = av.VideoFrame.from_ndarray(flat, format="nv12").to_ndarray(format="rgb24")
for x in (20, width - 20):
    assert colours[20, x, 0] > 200 and colours[20, x, 2] < 60, colours[20, x]
    assert colours[-20, x, 2] > 200 and colours[-20, x, 0] < 60, colours[-20, x]
picture.straighten(flat, [(0, 0)] * 4, 1280, 720)  # impossible corners do not crash

tall = picture.fit(picture.to_nv12(frames[0], 90), 320, 240)  # 240x320 becomes 180x240 with bars of 70
assert tall.shape == (360, 320)
assert tall[50, 60] < 30 and tall[50, 100] < 30 and tall[50, 200] > 200 and tall[50, 260] < 30
black = picture.fit(np.array([[16, 16], [16, 16], [128, 128]], np.uint8), 320, 240)
assert (black[:240] == 16).all() and (black[240:] == 128).all()

assert failure("ERR not paired\n") is phonecam.NotPaired
assert failure("OK4 " + "0" * 64 + " Somebody else\n") is ConnectionError
pc, old_phone = socket.socketpair()  # phones before 1.2 answer without encryption
old_phone.sendall(b"ERR wrong code\n")
try:
    phonecam.Phone(pc, PAIRING, 1440)
    raise AssertionError("must refuse")
except phonecam.Refused as error:
    assert "older version" in str(error)
pc.close()
old_phone.close()


# Stop ends a silent connection.
pc, connection, thread, phones = connect()
thread.join()
connection.stop.set()
assert list(connection.messages()) == []
try:
    connection.read(1)
    raise AssertionError("read must end")
except ConnectionError:
    pass
pc.close()
phones[0].close()


assert [phonecam_app.is_newer(*versions) for versions in (
    ("1.1", "1.0"), ("v1.10", "1.9"), ("2", "1.9"), ("1.1", "1.1"), ("1.1.0", "1.1"), ("1.0", "1.1"))] == [True] * 3 + [False] * 3


def capture(size, pixel_format, fps="30"):
    """Read a picture from the PhoneCam webcam the way a video app does."""
    options = {"video_size": size, "pixel_format": pixel_format, "framerate": fps}
    with av.open("video=PhoneCam", format="dshow", options=options) as webcam:
        for count, frame in enumerate(webcam.decode(video=0)):
            if count == 5:
                return frame.to_ndarray(format="nv12")


if sys.platform == "win32":
    # Refuse to disturb a webcam that is in use.
    with phonecam.mmap.mmap(-1, phonecam.WindowsCamera.SHARED_SIZE, tagname="Local\\PhoneCam") as shared:
        assert shared[:4] == bytes(4), "stop phonecam.py before running the test"
    camera = phonecam.WindowsCamera()
    camera.offer(320, 240, 60)
    assert camera.wanted() == (0, 0, 0)
    try:
        phonecam.WindowsCamera()
        raise AssertionError("only one may run")
    except SystemExit:
        pass
    shown = picture.to_nv12(frames[0], 0)
    stop = threading.Event()

    def feed():
        while not stop.is_set():
            camera.send(shown)
            time.sleep(1 / 30)

    feeder = threading.Thread(target=feed)
    feeder.start()
    try:
        for pixel_format in ("nv12", "yuyv422"):
            assert bright_corner(capture("320x240", pixel_format)) == ((320, 240), "tl")
            wide = capture("1280x720", pixel_format)  # 4:3 in 16:9: whole picture, 160 px black bars
            assert wide[100, 150] < 30 and wide[100, 170] > 200 and wide[100, 1129] < 30, "bars"
            assert wide[350, 600] > 200 and wide[370, 600] < 30, "scaling"
        shown = picture.to_nv12(frames[0], 90)  # phone turned to portrait while streaming
        time.sleep(0.2)
        with av.open("video=PhoneCam", format="dshow", options={"video_size": "1280x720", "framerate": "60"}) as webcam:
            next(webcam.decode(video=0))
            assert camera.wanted() == (1280, 720, 60), camera.wanted()
        time.sleep(0.2)
        assert camera.wanted() == (0, 0, 0), "reader must sign off"
        for fps in (24, 90, 120):
            camera.offer(320, 240, fps)
            with av.open("video=PhoneCam", format="dshow", options={"video_size": "320x240", "framerate": str(fps)}) as webcam:
                next(webcam.decode(video=0))
                assert camera.wanted() == (320, 240, fps), camera.wanted()
        turned = capture("640x480", "nv12")  # 240x320 becomes 360x480 with bars of 140
        assert turned[100, 130] < 30 and turned[100, 200] < 30 and turned[100, 400] > 200
    finally:
        stop.set()
        feeder.join()
        camera.blank()
    assert capture("640x480", "nv12")[:480].max() < 30, "black after blank"
    camera.close()
elif os.path.exists("/dev/video0"):  # needs v4l2loopback
    camera = phonecam.LinuxCamera()
    camera.offer(320, 240, 30)
    assert camera.wanted() == (0, 0, 0), "nobody uses it yet"
    stop = threading.Event()

    def feed():
        while not stop.is_set():
            camera.send(picture.to_nv12(frames[0], 0))
            time.sleep(1 / 30)

    feeder = threading.Thread(target=feed)
    feeder.start()
    app = subprocess.Popen([sys.executable, "-c", """if True:
        import av, time
        with av.open("/dev/video0", format="v4l2") as webcam:
            for count, frame in enumerate(webcam.decode(video=0)):
                if count == 60:
                    image = frame.to_ndarray(format="gray")
                    print(frame.width, frame.height, image[10, 10] > 200, image[230, 310] < 50)
                    break"""], stdout=subprocess.PIPE, text=True)
    time.sleep(1.5)
    assert camera.wanted() == (320, 240, 30), "an app uses it"
    assert app.communicate(timeout=10)[0].split() == ["320", "240", "True", "True"]
    time.sleep(1.1)
    assert camera.wanted() == (0, 0, 0), "the app closed it"
    stop.set()
    feeder.join()
    camera.close()
    print("Linux webcam works")
print("ok")
