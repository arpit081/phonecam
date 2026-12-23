"""Makes the phone's microphone available as a microphone on this PC. The sound is 48 kHz, 16 bit, mono."""
import subprocess
import sys
import threading

BYTES_PER_MS = 96


class Missing(Exception):
    """This PC has nothing that can act as a microphone."""


class WindowsMicrophone:
    """Windows accepts only signed drivers as microphones, so play into VB-CABLE: apps then hear its other end."""
    name = "CABLE Output"

    def __init__(self):
        import sounddevice
        devices = [(i, d) for i, d in enumerate(sounddevice.query_devices())
                   if d["name"].startswith("CABLE Input") and d["max_output_channels"]]
        # DirectSound converts to whatever rate the cable is set to.
        devices.sort(key=lambda d: sounddevice.query_hostapis(d[1]["hostapi"])["name"] != "Windows DirectSound")
        if not devices:
            raise Missing("Install the free VB-CABLE driver first, then restart PhoneCam")
        self.waiting = bytearray()
        self.lock = threading.Lock()
        self.stream = sounddevice.RawOutputStream(48000, 480, devices[0][0], 1, "int16", "low", callback=self.play)
        self.stream.start()

    def play(self, out, frames, time, status):
        with self.lock:
            data = bytes(self.waiting[:len(out)])
            del self.waiting[:len(out)]
        out[:] = data + bytes(len(out) - len(data))

    def write(self, data):
        with self.lock:
            self.waiting += data
            if len(self.waiting) > 200 * BYTES_PER_MS:  # the clocks differ, or the network stalled: catch up
                del self.waiting[:-60 * BYTES_PER_MS]

    def close(self):
        self.stream.close()


class LinuxMicrophone:
    """PulseAudio and PipeWire can add a microphone without a driver."""
    name = "PhoneCam"

    def __init__(self):
        self.modules = []
        try:
            for module in (("module-null-sink", "sink_name=phonecam_in", "sink_properties=device.description=PhoneCam-internal"),
                           ("module-remap-source", "master=phonecam_in.monitor", "source_name=phonecam",
                            "source_properties=device.description=PhoneCam")):
                self.modules.append(subprocess.run(["pactl", "load-module", *module], capture_output=True, text=True, check=True).stdout.strip())
            self.player = subprocess.Popen(["pacat", "--playback", "--device=phonecam_in", "--raw", "--rate=48000", "--channels=1",
                                            "--format=s16le", "--latency-msec=40"], stdin=subprocess.PIPE)
        except (OSError, subprocess.CalledProcessError):
            self.unload()
            raise Missing("Install pulseaudio-utils first")

    def write(self, data):
        try:
            self.player.stdin.write(data)
            self.player.stdin.flush()
        except OSError:  # the sound server restarted
            pass

    def unload(self):
        for module in reversed(self.modules):
            subprocess.run(["pactl", "unload-module", module], capture_output=True)

    def close(self):
        self.player.kill()
        self.unload()


Microphone = WindowsMicrophone if sys.platform == "win32" else LinuxMicrophone
