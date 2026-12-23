"""Read-only input inspection and measured H.264 alternatives for a local collection."""

from __future__ import annotations

import json
import math
import re
import subprocess
import tempfile
from fractions import Fraction
from pathlib import Path

import numpy as np

# Read media containers directly. A file selected by the user must not start
# network requests, launch a playlist or implicitly load a sequence of siblings.
_INPUT = [
    "-protocol_whitelist",
    "file",
    "-format_whitelist",
    "mov,matroska,webm,avi,flv,mpegts,mpeg,asf,ogg",
]
_FFMPEG = [
    "ffmpeg",
    "-nostdin",
    "-hide_banner",
    "-loglevel",
    "error",
    "-xerror",
    "-filter_threads",
    "1",
    "-filter_complex_threads",
    "1",
]
_INPUT_ARGS = [*_INPUT, "-threads", "2", "-i"]


def _run(command: list, timeout: float) -> str:
    try:
        return subprocess.run(
            command,
            check=True,
            capture_output=True,
            stdin=subprocess.DEVNULL,
            timeout=timeout,
            encoding="utf-8",
            errors="replace",
        ).stdout
    except subprocess.TimeoutExpired as error:
        raise ValueError("Media processing timed out. Keep the original.") from error
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or "").strip().splitlines()
        reason = detail[0][:220] if detail else "Unable to decode the file."
        raise ValueError(f"Media processing failed. {reason}") from error
    except FileNotFoundError as error:
        raise ValueError("Install FFmpeg and ffprobe to process videos.") from error


def _number(value, fallback=0.0) -> float:
    try:
        result = float(value)
        if math.isfinite(result):
            return result
    except (ValueError, TypeError):
        pass
    return fallback


def _protection(video, streams, hdr: bool, rotation: int) -> str:
    if hdr:
        return "HDR video. Keep the original to retain its dynamic range."
    if video.get("pix_fmt") not in {"yuv420p", "yuvj420p", "nv12"}:
        return "Preserving the original color depth or chroma format."
    if rotation % 90 or video["width"] % 2 or video["height"] % 2:
        return "Preserving the original orientation and frame dimensions."
    if video.get("field_order", "unknown") not in {"unknown", "progressive"}:
        return "Preserving interlaced footage."
    if any(s is not video and s.get("codec_type") != "audio" for s in streams):
        return "Additional tracks detected. Keep the original to preserve them."
    if any(
        s.get("codec_type") == "audio"
        and s.get("codec_name") not in {"aac", "mp3", "ac3", "eac3", "alac", "opus"}
        for s in streams
    ):
        return "Keeping the original audio format."
    return ""


def probe(path: Path) -> dict:
    """Inspect the primary video stream. Width and height are in display orientation."""
    path = Path(path).resolve()
    if not path.is_file():
        raise ValueError("Video file not found.")
    data = json.loads(
        _run(
            [
                "ffprobe",
                "-v",
                "error",
                *_INPUT,
                "-show_format",
                "-show_streams",
                "-print_format",
                "json",
                path,
            ],
            45,
        )
    )
    streams = data.get("streams", [])
    video = next(
        (
            v
            for v in streams
            if v.get("codec_type") == "video" and not v.get("disposition", {}).get("attached_pic")
        ),
        None,
    )
    if video is None:
        raise ValueError("This file has no video track.")
    width, height = int(video.get("width", 0)), int(video.get("height", 0))
    duration = _number(video.get("duration")) or _number(data["format"].get("duration"))
    if duration <= 0 or width <= 0 or height <= 0:
        raise ValueError("Video duration or dimensions are unavailable.")
    side = video.get("side_data_list", [])
    angle = next(
        (s["rotation"] for s in side if "rotation" in s), video.get("tags", {}).get("rotate", 0)
    )
    rotation = round(_number(angle)) % 360
    if rotation in {90, 270}:
        width, height = height, width
    hdr = (
        video.get("color_transfer") in {"smpte2084", "arib-std-b67"}
        or video.get("color_primaries") == "bt2020"
        or video.get("codec_tag_string") in {"dvh1", "dvhe"}
        or any(
            re.search(
                "DOVI|HDR|mastering display|content light", s.get("side_data_type", ""), re.IGNORECASE
            )
            for s in side
        )
    )
    try:
        fps = float(Fraction(video.get("avg_frame_rate", "0/1")))
    except (ValueError, ZeroDivisionError):
        fps = 0.0
    tracks = [s.get("codec_name", "") for s in streams if s.get("codec_type") == "audio"]
    return {
        "size": path.stat().st_size,
        "duration": duration,
        "width": width,
        "height": height,
        "rotation": rotation,
        "codec": video.get("codec_name", "unknown"),
        "fps": fps,
        "frames": int(_number(video.get("nb_frames"))),
        "audio": bool(tracks),
        "audio_count": len(tracks),
        "audio_codecs": tracks,
        "hdr": hdr,
        "skip_reason": _protection(video, streams, hdr, rotation),
        "index": int(video["index"]),
        "time_base": video.get("time_base", "0"),
        "full_range": video.get("color_range") == "pc" or video.get("pix_fmt") == "yuvj420p",
    }


def _measure(src, encoded, info, after, timeout):
    """Compare decoded frames. VFR frame times provide real review positions."""
    for key in ("width", "height", "audio_codecs"):
        if info[key] != after[key]:
            raise ValueError("The exported track layout changed. Keep the original.")
    if abs(info["duration"] - after["duration"]) > max(0.1, 2 / max(info["fps"], 1)):
        raise ValueError("Duration mismatch in the compressed file.")
    if info["frames"] and info["frames"] != after["frames"]:
        raise ValueError("Frame count changed during compression.")

    graph = (
        f"[0:{info['index']}]settb=AVTB,setpts=PTS-STARTPTS[ref];"
        "[1:v:0]settb=AVTB,setpts=PTS-STARTPTS[enc];"
        "[ref][enc]ssim=ts_sync_mode=nearest,metadata=mode=print:key=lavfi.ssim.All:file=-"
    )
    report = _run(
        [
            *_FFMPEG,
            *_INPUT_ARGS,
            src,
            *_INPUT_ARGS,
            encoded,
            "-filter_complex",
            graph,
            "-an",
            "-f",
            "null",
            "-",
        ],
        timeout,
    )
    # The source is the main SSIM input, so this also checks frame counts
    # for formats like WebM whose header does not include nb_frames.
    values = np.fromiter((float(v) for v in re.findall(r"lavfi\.ssim\.All=(\S+)", report)), float)
    if len(values) == 0 or len(values) != after["frames"] or not np.isfinite(values).all():
        raise ValueError("Could not verify every frame of the compressed video.")
    position = int(values.argmin())
    when = next(m[1] for i, m in enumerate(re.finditer(r"pts_time:(\S+)", report)) if i == position)
    quality = float(np.clip(np.percentile(values, 5, method="higher"), 0, 1))
    return quality, max(0.0, min(_number(when), info["duration"]))


def transcode(path: Path, output: Path, info: dict, crf: int) -> dict:
    """Create a new MP4 after a successful encode, track check and full-frame SSIM pass."""
    src, out = Path(path).resolve(), Path(output).absolute()
    if info.get("skip_reason"):
        raise ValueError(info["skip_reason"])
    if not 0 <= crf <= 51:
        raise ValueError("CRF must be between 0 and 51.")
    if out.exists() or out.is_symlink():
        raise ValueError("Output file already exists.")
    out.parent.mkdir(parents=True, exist_ok=True)
    timeout = max(120, info["duration"] * 8)
    # FFmpeg autorotation bakes phone orientation into the display pixels.
    # Preserve timestamps, including variable frame intervals, and copy audio.
    with tempfile.TemporaryDirectory(dir=out.parent) as folder:
        dest = Path(folder) / "encoded.mp4"
        _run(
            [
                *_FFMPEG,
                "-n",
                *_INPUT_ARGS,
                src,
                "-map",
                f"0:{info['index']}",
                "-map",
                "0:a?",
                "-map_metadata",
                "0",
                "-map_chapters",
                "0",
                "-c:v",
                "libx264",
                "-threads:v",
                "2",
                "-preset",
                "veryfast",
                "-crf",
                str(crf),
                "-pix_fmt",
                "yuvj420p" if info["full_range"] else "yuv420p",
                "-fps_mode:v",
                "passthrough",
                "-enc_time_base:v",
                info["time_base"],
                "-c:a",
                "copy",
                "-movflags",
                "+faststart+use_metadata_tags",
                dest,
            ],
            timeout,
        )
        after = probe(dest)
        quality, worst = _measure(src, dest, info, after, timeout)
        # Publish atomically without ever replacing another file.
        try:
            out.hardlink_to(dest)
        except FileExistsError as error:
            raise ValueError("Output file already exists.") from error
        return {"size": after["size"], "quality": quality, "worst": worst, "crf": crf}
