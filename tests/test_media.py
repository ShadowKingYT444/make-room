import subprocess
from pathlib import Path

import pytest

from room.media import probe, transcode


def ff(*args):
    return subprocess.check_output(
        ["ffmpeg", "-hide_banner", "-nostdin", "-v", "error", *map(str, args)],
        stderr=subprocess.PIPE,
    )


def sample(src: Path, *, audio=False):
    args = ["-f", "lavfi", "-i", "testsrc2=size=160x96:rate=24:duration=1.5"]
    if audio:
        args += [
            "-f",
            "lavfi",
            "-i",
            "sine=d=1.5",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-map",
            "1:a",
            "-c:a",
            "aac",
        ]
    ff(*args, "-c:v", "libx264", "-threads", "1", "-metadata", "title=Demo day", src)


def test_silent_file_and_smallest_quality_point(tmp_path):
    src = tmp_path / "input.mp4"
    out = tmp_path / "compressed.mp4"
    sample(src)
    info = probe(src)
    assert info["duration"] == pytest.approx(1.5, abs=0.05)
    assert (info["width"], info["height"], info["codec"]) == (160, 96, "h264")
    assert info["size"] == src.stat().st_size
    assert not info["audio"] and not info["skip_reason"]
    measured = transcode(src, out, info, 34)
    assert measured["size"] == out.stat().st_size and measured["crf"] == 34
    assert 0 < measured["quality"] < 1
    assert 0 <= measured["worst"] < info["duration"]
    assert probe(out)["frames"] == 36
    with pytest.raises(ValueError):
        transcode(src, src, info, 24)
    assert src.stat().st_size == info["size"]


def test_rotate_and_copy_multiple_audio_tracks(tmp_path):
    raw, src, out = [tmp_path / name for name in ("raw.mp4", "port rait's #12.mp4", "out.mp4")]
    sample(raw, audio=True)
    ff("-display_rotation:v:0", "90", "-i", raw, "-map", "0", "-c", "copy", src)
    info = probe(src)
    assert (info["width"], info["height"]) == (96, 160)
    assert info["audio"] and info["audio_count"] == 2
    transcode(src, out, info, 29)
    after = probe(out)
    assert (after["width"], after["height"]) == (96, 160)
    assert after["audio_count"] == 2

    def aac(path, i):
        return ff("-i", path, "-map", f"0:a:{i}", "-c:a", "copy", "-f", "adts", "-")

    for i in range(2):
        assert aac(src, i) == aac(out, i)
    assert b"Demo day" in ff("-i", out, "-f", "ffmetadata", "-")


def test_fail_closed_on_hdr_and_invalid_media(tmp_path):
    src, hdr, out = [tmp_path / n for n in ("src.mp4", "hdr.mp4", "out.mp4")]
    sample(src)
    ff("-i", src, "-c", "copy", "-bsf:v", "h264_metadata=transfer_characteristics=16", hdr)
    info = probe(hdr)
    assert info["hdr"] and info["skip_reason"]
    with pytest.raises(ValueError, match="HDR"):
        transcode(hdr, out, info, 24)
    assert not out.exists()
    out.write_bytes(b"not video")
    with pytest.raises(ValueError):
        probe(out)
    assert out.read_bytes() == b"not video"


def test_container_without_frame_count_and_irregular_timestamps(tmp_path):
    src = tmp_path / "irregular.mkv"
    out = tmp_path / "copy.mp4"
    ff(
        "-f",
        "lavfi",
        "-i",
        "testsrc2=size=192x128:rate=30:duration=2",
        "-vf",
        "select=not(mod(n\\,2))*lt(n\\,30)+gte(n\\,30)",
        "-fps_mode",
        "vfr",
        "-c:v",
        "libx264",
        "-threads",
        "1",
        src,
    )
    info = probe(src)
    assert info["frames"] == 0
    result = transcode(src, out, info, 29)
    assert 0 < result["quality"] < 1
    assert probe(out)["frames"] == 45

    def frame_pts(path):
        data = subprocess.check_output(
            [
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "packet=pts_time",
                "-of",
                "csv=p=0",
                path,
            ]
        )
        return sorted(float(line) for line in data.splitlines())

    assert frame_pts(out) == pytest.approx(frame_pts(src), abs=0.001)


def test_validation_failure_leaves_no_artifact(tmp_path):
    src = tmp_path / "input.mp4"
    out = tmp_path / "output.mp4"
    sample(src)
    original = src.read_bytes()
    bad_header = {**probe(src), "frames": 34}
    with pytest.raises(ValueError, match="Frame count"):
        transcode(src, out, bad_header, 24)
    assert not out.exists()
    assert src.read_bytes() == original
