"""Changes to the webcam picture. Pictures are NV12 arrays: the brightness rows, then half as many rows of colour."""
from concurrent.futures import ThreadPoolExecutor
from functools import lru_cache

import av
import av.filter
import numpy as np
from PIL import Image, ImageDraw, ImageFont

workers = ThreadPoolExecutor(6)


def size_of(image):
    return image.shape[1], image.shape[0] * 2 // 3


TURNS = {90: (("transpose", "clock"),), 180: (("hflip", None), ("vflip", None)), 270: (("transpose", "cclock"),)}


@lru_cache(1)
def turner(width, height, rotate):
    """FFmpeg turns 4K in 5 ms on several cores; numpy takes 13 ms, and 77 ms for pictures 4096 wide."""
    graph = av.filter.Graph()
    graph.threads = 6
    steps = [graph.add_buffer(width=width, height=height, format="nv12", time_base="1/1000")]
    steps += [graph.add(*step) for step in TURNS[rotate]] + [graph.add("buffersink")]
    for step, after in zip(steps, steps[1:]):
        step.link_to(after)
    graph.configure()
    return graph


def to_nv12(frame, rotate):
    frame = frame.reformat(format="nv12")
    if rotate:
        graph = turner(frame.width, frame.height, rotate)
        graph.push(frame)
        frame = graph.pull()
    return frame.to_ndarray()


def scaled(image, width, height, pixels="nv12"):
    return av.VideoFrame.from_ndarray(image, format="nv12").reformat(width, height, pixels, interpolation="AREA").to_ndarray()


def fit(image, width, height):
    """Scale the whole picture into width x height with black bars; never crops."""
    w, h = size_of(image)
    if (w, h) == (width, height):
        return image
    scale = min(width / w, height / h)
    w, h = int(w * scale) & ~1, int(h * scale) & ~1
    small = scaled(image, w, h)
    x, y = (width - w) // 2 & ~1, (height - h) // 2 & ~1
    out = np.full((height * 3 // 2, width), 128, np.uint8)
    out[:height] = 16
    out[y:y + h, x:x + w] = small[:h]
    out[height + y // 2:height + (y + h) // 2, x:x + w] = small[h:]
    return out


def preview(image, width, height):
    """A small RGB copy that fits into width x height."""
    w, h = size_of(image)
    scale = min(width / w, height / h)
    return scaled(image, max(2, int(w * scale) & ~1), max(2, int(h * scale) & ~1), "rgb24")


def straighten(image, corners, width, height):
    """Turn the four-cornered area into an upright rectangle of at most width x height.
    Corners are fractions of the picture, clockwise from the top left."""
    w, h = size_of(image)
    points = np.array(corners, float) * (w, h)
    sides = np.linalg.norm(points - np.roll(points, -1, 0), axis=1)  # top, right, bottom, left
    page = max(sides[0], sides[2], 2), max(sides[1], sides[3], 2)
    scale = min(width / page[0], height / page[1])
    w2, h2 = max(16, int(page[0] * scale) & ~1), max(16, int(page[1] * scale) & ~1)

    # Where each point of the result comes from: x = (ax + by + c) / (gx + hy + 1), and the same for y.
    rows, values = [], []
    for (x, y), (u, v) in zip(((0, 0), (w2, 0), (w2, h2), (0, h2)), points):
        rows += [[x, y, 1, 0, 0, 0, -u * x, -u * y], [0, 0, 0, x, y, 1, -v * x, -v * y]]
        values += [u, v]
    try:
        a, b, c, d, e, f, g, k = np.linalg.solve(rows, values)
    except np.linalg.LinAlgError:  # corners on one line
        return image

    def warp(plane, factor):  # factor 2: the colours have half the size
        source, wide, high = Image.fromarray(plane), w2 // factor, h2 // factor
        step = -(-high // 6)

        def strip(top):
            o = 1 + k * factor * top
            return np.asarray(source.transform((wide, min(step, high - top)), Image.Transform.PERSPECTIVE, (
                a / o, b / o, (b * top + c / factor) / o, d / o, e / o, (e * top + f / factor) / o,
                g * factor / o, k * factor / o), Image.Resampling.BILINEAR))
        return [workers.submit(strip, top) for top in range(0, high, step)]

    parts = [warp(image[:h], 1), warp(image[h:, 0::2], 2), warp(image[h:, 1::2], 2)]
    luma, u, v = (np.concatenate([part.result() for part in plane]) for plane in parts)
    return np.concatenate([luma, np.stack([u, v], -1).reshape(h2 // 2, w2)])


def be_right_back(width, height):
    picture = Image.new("RGB", (width, height), "#141415")
    draw = ImageDraw.Draw(picture)
    unit = min(width, height)
    draw.text((width / 2, height / 2), "Be right back", "#ededed", ImageFont.load_default(unit // 8), "mm")
    return av.VideoFrame.from_ndarray(np.asarray(picture), format="rgb24").reformat(format="nv12").to_ndarray()
