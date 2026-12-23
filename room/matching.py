"""Match likely shared footage using frame sequences and independent audio evidence.

A match is a suggestion for review, never proof of identical files. Times are
half-open, in seconds. Sections past the decode budget are left for review.
"""

import heapq
import itertools
import json
import math
import subprocess
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from scipy.signal import correlate
from scipy.spatial import cKDTree

from .media import _INPUT

LIMIT_SECONDS = 1200
FPS, RATE = 30, 6000
SAMPLES = RATE // FPS
FRAME_BYTES = 32 * 18 * 3 // 2  # YUV420p thumbnail


@dataclass
class Fingerprint:
    duration: float
    frames: np.ndarray
    sound: np.ndarray | None
    index: cKDTree


def _run(*args):
    return subprocess.run(args, capture_output=True, check=True, timeout=900).stdout


def fingerprint(path: Path, duration: float) -> Fingerprint:
    """Decode at most 20 minutes, using no network protocols."""
    if not math.isfinite(duration) or duration <= 0:
        raise ValueError("A positive video duration is required.")
    seconds = min(duration, LIMIT_SECONDS)
    # A cut at a non-frame time can start with audio before the first picture.
    # The library uses video duration. Normalize both streams to that origin,
    # so fps does not insert a copy of the first frame and drop the last one.
    info = json.loads(
        _run(
            "ffprobe",
            "-v",
            "error",
            *_INPUT,
            "-show_entries",
            "stream=codec_type,start_time:stream_disposition=attached_pic:format=start_time",
            "-of",
            "json",
            str(path),
        )
    )
    streams = info.get("streams", [])
    primary = next(
        (
            s
            for s in streams
            if s["codec_type"] == "video" and not s.get("disposition", {}).get("attached_pic")
        ),
        None,
    )
    if not primary:
        raise ValueError("No video stream.")
    base = float(info["format"].get("start_time", 0))
    delay = float(primary.get("start_time", base)) - base
    cmd = [
        "ffmpeg",
        "-nostdin",
        "-v",
        "error",
        "-threads",
        "2",
        *_INPUT,
        "-i",
        str(path),
        "-t",
        str(seconds),
        "-threads",
        "1",
        "-filter_threads",
        "1",
    ]
    video = _run(
        *cmd,
        "-map",
        "0:V:0",
        "-an",
        "-vf",
        f"setpts=PTS-STARTPTS,fps={FPS},scale=32:18:flags=area,format=yuv420p",
        "-frames:v",
        str(math.ceil(seconds * FPS)),
        "-f",
        "rawvideo",
        "-",
    )
    frames = np.frombuffer(video, np.uint8).reshape(-1, FRAME_BYTES)
    if not len(frames):
        raise ValueError("No frames decoded.")
    # Coarse 4x3 luma index for proposing offsets, verified later with colour.
    thumb = frames[:, : 32 * 18].reshape(-1, 3, 6, 4, 8).mean(axis=(2, 4))
    index = cKDTree(thumb.reshape(-1, 12))
    sound = None
    if any(s["codec_type"] == "audio" for s in streams):
        pcm = _run(
            *cmd,
            "-map",
            "0:a:0",
            "-vn",
            "-ac",
            "1",
            "-af",
            f"asetpts=PTS-({delay})/TB,aresample={RATE}:async=1:first_pts=0",
            "-f",
            "s16le",
            "-",
        )
        sound = np.frombuffer(pcm, "<i2")
        if not len(sound):
            raise ValueError("Audio track could not be decoded.")
    return Fingerprint(seconds, frames, sound, index)


def _offsets(a, b):
    """Vote for candidate offsets instead of allocating a frame-pair matrix."""
    query = np.arange(0, len(a.frames), FPS // 5)
    distances, indices = b.index.query(a.index.data[query], k=2, distance_upper_bound=18)
    deltas = (indices - query[:, None])[np.isfinite(distances)]
    if len(deltas) < 3:
        return []
    zero = len(a.frames) - 1
    votes = np.bincount(deltas + zero, minlength=zero + len(b.frames))
    shifts = []
    for _ in range(6):
        k = int(votes.argmax())
        if votes[k] < 3:
            break
        shifts.append(k - zero)
        votes[max(k - 2, 0) : k + 3] = 0
    # Sound can resolve ambiguous timing over a mostly still picture.
    if a.sound is not None and b.sound is not None:

        def envelope(pcm):
            parts = pcm[: len(pcm) // 60 * 60].reshape(-1, 60).astype(np.float32)
            energy = np.log1p(np.std(parts, axis=1))
            return energy - energy.mean()

        if min(len(a.sound), len(b.sound)) >= RATE:
            x, y = envelope(a.sound), envelope(b.sound)
            weights = correlate(y, x, method="fft")
            peak = int(weights.argmax())
            if weights[peak] > 0.15 * np.linalg.norm(x) * np.linalg.norm(y):
                shifts.append(round((peak - len(x) + 1) * FPS / 100))
    return list(dict.fromkeys(shifts + [0, len(b.frames) - len(a.frames)]))


def _equal_frames(left, right):
    # Bound peak memory even on long videos. Check local differences too.
    out = np.empty(len(left), dtype=bool)
    for i in range(0, len(left), 1024):
        part = slice(i, i + 1024)
        errors = np.abs(left[part].astype(np.float32) - right[part])
        out[part] = (np.mean(errors * errors, axis=1) < 25) & (errors.max(axis=1) < 42)
    return out


def _picture(left, right):
    ok = _equal_frames(left, right)
    # A cut between sample times may shift the closest frame by one tick.
    # Require both pictures to be present to flag a one-sided insertion.
    bad = np.where(~ok)[0]
    if len(bad) and len(bad) < 0.85 * len(ok):
        prev, following = np.maximum(bad - 1, 0), np.minimum(bad + 1, len(ok) - 1)
        recover_a = _equal_frames(left[bad], right[prev]) | _equal_frames(left[bad], right[following])
        recover_b = _equal_frames(right[bad], left[prev]) | _equal_frames(right[bad], left[following])
        ok[bad] = recover_a & recover_b
    return ok


def _samples(pcm, start, count):
    if pcm is None:
        return np.zeros(count, np.float32)
    samples = pcm[max(0, start) : max(0, start + count)].astype(np.float32)
    before = min(count, max(-start, 0))
    if len(samples) < count:
        samples = np.pad(samples, (before, count - before - len(samples)))
    return samples


def _sound(a, b, first, second, count):
    """Check audible blocks in both directions after refining subframe lag."""
    n = count * SAMPLES
    x = _samples(a.sound, first * SAMPLES, n)
    y = _samples(b.sound, second * SAMPLES, n)
    if a.sound is not None and b.sound is not None:
        # Refine the visual offset in a window with energy in both recordings.
        window = min(count, FPS * 2)
        joint = np.minimum(
            np.std(x.reshape(count, SAMPLES), axis=1), np.std(y.reshape(count, SAMPLES), axis=1)
        )
        anchor = int(np.convolve(joint, np.ones(window), "valid").argmax()) * SAMPLES
        select = x[anchor : anchor + window * SAMPLES]
        margin = SAMPLES * 2
        band = _samples(b.sound, second * SAMPLES + anchor - margin, len(select) + 2 * margin)
        cross = correlate(band, select, mode="valid", method="fft")
        lag = int(cross.argmax()) - margin
        if lag and cross.max() > 0 and cross.max() > cross[margin] * 1.01:
            y = _samples(b.sound, second * SAMPLES + lag, n)

    x, y = x.reshape(count, SAMPLES), y.reshape(count, SAMPLES)
    nx, ny = np.linalg.norm(x, axis=1), np.linalg.norm(y, axis=1)
    corr = np.einsum("ij,ij->i", x, y) / np.maximum(nx * ny, 1)
    quiet = 10 * math.sqrt(SAMPLES)
    same = (corr >= 0.88) & (nx > quiet) & (ny > quiet)
    # AAC encoder priming can distort the first few milliseconds. Only
    # corroborate a borderline first block if the rest and its neighbour agree.
    if (first == 0 or second == 0) and same[1] and 0.75 <= corr[0] < 0.88:
        u, v = x[0, RATE // 100 :], y[0, RATE // 100 :]
        same[0] = u @ v > 0.95 * np.linalg.norm(u) * np.linalg.norm(v)

    def retained(norm, frames):
        silent = norm <= quiet
        # A mute can have a few milliseconds of AAC bleed at its leading
        # edge. This only counts as silence going from muted to full sound.
        edge = np.flatnonzero(same[:-2] & silent[2:] & ~silent[1:-1]) + 1
        tail = frames[edge, RATE // 200 :]
        silent[edge] = np.linalg.norm(tail, axis=1) <= 10 * math.sqrt(tail.shape[1])
        return same | silent

    return retained(nx, x), retained(ny, y), same


def _runs(mask):
    edges = np.flatnonzero(np.diff(np.r_[False, mask, False]))
    return edges.reshape(-1, 2)


def _piece(a, b, i, j, audio_ok):
    def end_time(fp, k):
        return fp.duration if abs(k / FPS - fp.duration) < 0.5 / FPS else k / FPS

    changes = np.flatnonzero(np.diff(audio_ok)) + 1
    bounds = np.r_[0, changes, len(audio_ok)]
    return [
        {
            "start": round(float(i + lo) / FPS, 6),
            "end": round(float(end_time(a, i + hi)), 6),
            "other_start": round(float(j + lo) / FPS, 6),
            "other_end": round(float(end_time(b, j + hi)), 6),
            "audio": bool(audio_ok[lo]),
        }
        for lo, hi in itertools.pairwise(bounds)
    ]


def compare(a: Fingerprint, b: Fingerprint) -> tuple[list[dict], list[dict]]:
    """Find reciprocal visual runs, noting separately where sound is not retained."""
    candidates = []
    for shift in _offsets(a, b):
        i, j = max(0, -shift), max(0, shift)
        length = min(len(a.frames) - i, len(b.frames) - j)
        if length < FPS:
            continue
        left, right = a.frames[i : i + length], b.frames[j : j + length]
        if not _equal_frames(left[::6], right[::6]).any():
            continue
        for start, end in _runs(_picture(left, right)):
            count = end - start
            if count < FPS:
                continue
            ai, bj = int(i + start), int(j + start)
            sound_a, sound_b, same = _sound(a, b, ai, bj, count)
            # An unmoving scene with no sound anchors is inherently ambiguous.
            motion = np.std(a.index.data[ai : ai + count : 5], axis=0).max()
            if same.sum() < FPS / 3 and motion < 2:
                continue
            candidates.append((int(count + same.sum()), ai, bj, sound_a, sound_b))

    # Strongest alignment first. Never claim that one short clip preserves
    # all repetitions of that clip in a longer recording.
    used_a, used_b = np.zeros(len(a.frames), bool), np.zeros(len(b.frames), bool)
    ab, ba = [], []
    for _, i, j, sound_a, sound_b in sorted(candidates, key=lambda row: -row[0]):
        n = len(sound_a)
        for lo, hi in _runs(~(used_a[i : i + n] | used_b[j : j + n])):
            if hi - lo < FPS:
                continue
            used_a[i + lo : i + hi] = True
            used_b[j + lo : j + hi] = True
            ab.extend(_piece(a, b, i + lo, j + lo, sound_a[lo:hi]))
            ba.extend(_piece(b, a, j + lo, i + lo, sound_b[lo:hi]))
    return sorted(ab, key=lambda m: m["start"]), sorted(ba, key=lambda m: m["start"])


def match(a: Fingerprint, b: Fingerprint) -> list[dict]:
    return compare(a, b)[0]


def coverage(duration: float, matches: dict[str, list[dict]]) -> list[dict]:
    """Partition an original by the union of retained copies. Times are seconds."""
    if duration <= 0:
        return []
    additions = {}
    edges = {0.0, duration}
    for source, pieces in matches.items():
        for part in pieces:
            start, end = max(0.0, part["start"]), min(duration, part["end"])
            if end <= start:
                continue
            edges.update((start, end))
            # Prefer longer supporting intervals among equally strong evidence.
            item = (not part["audio"], -end, source, part["other_start"] - part["start"])
            additions.setdefault(start, []).append(item)
    active, result = [], []
    edges = sorted(edges)
    for start, end in itertools.pairwise(edges):
        for item in additions.get(start, ()):
            heapq.heappush(active, item)
        while active and -active[0][1] <= start:
            heapq.heappop(active)
        if active:
            lost, _, source, offset = active[0]
            kind = "audio" if lost else "covered"
            other_start = round(start + offset, 6)
        else:
            kind, source, other_start = "unique", None, None
        if result:
            prev = result[-1]
            contiguous = other_start is None or (
                prev["other_start"] is not None
                and abs(other_start - prev["other_start"] - (start - prev["start"])) < 1e-5
            )
            if kind == prev["kind"] and source == prev["source"] and contiguous:
                prev["end"] = end
                continue
        result.append(
            {"start": start, "end": end, "kind": kind, "source": source, "other_start": other_start}
        )
    return result
