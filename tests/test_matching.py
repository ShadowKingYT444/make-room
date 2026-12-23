"""Regression cases for multi-file loss previews, including real FFmpeg cuts."""

import shutil
import subprocess

import pytest

from room.matching import compare, coverage, fingerprint, match
from room.media import probe


def span(start, end, offset=0, audio=True):
    return {
        "start": start,
        "end": end,
        "other_start": start + offset,
        "other_end": end + offset,
        "audio": audio,
    }


def ranges(report):
    return [(s["start"], s["end"], s["kind"]) for s in report]


def test_coverage_partitions_and_prefers_sound():
    matches = {
        "mute": [span(0, 10, 2, False)],
        "original": [span(2, 5, -1), span(5, 8, -1)],
        "third": [span(4, 5)],
    }
    report = coverage(12, matches)
    assert ranges(report) == [(0, 2, "audio"), (2, 8, "covered"), (8, 10, "audio"), (10, 12, "unique")]
    assert [(s["source"], s["other_start"]) for s in report] == [
        ("mute", 2),
        ("original", 1),
        ("mute", 10),
        (None, None),
    ]
    assert ranges(coverage(10, {})) == [(0, 10, "unique")]
    assert coverage(0, {}) == []


def test_simultaneous_removal_loses_last_remaining_excerpts():
    left = [span(0, 5)]
    right = [span(7, 12, -7)]
    bridge = [span(4, 8, -4)]
    all_kept = {"a": left, "b": right, "c": bridge}
    assert {s["kind"] for s in coverage(12, all_kept)} == {"covered"}
    assert ranges(coverage(12, {"a": left, "b": right})) == [
        (0, 5, "covered"),
        (5, 7, "unique"),
        (7, 12, "covered"),
    ]


@pytest.fixture(scope="module")
def videos(tmp_path_factory):
    if not shutil.which("ffmpeg"):
        pytest.skip("FFmpeg required")
    folder = tmp_path_factory.mktemp("cuts")

    def make(name, *args):
        path = folder / (name + ".mp4")
        subprocess.run(
            [
                "ffmpeg",
                "-nostdin",
                "-loglevel",
                "error",
                "-threads",
                "2",
                *args,
                "-c:v",
                "libx264",
                "-preset",
                "ultrafast",
                "-threads",
                "2",
                "-c:a",
                "aac",
                path,
            ],
            check=True,
        )
        return path

    movie = make(
        "full",
        "-f",
        "lavfi",
        "-i",
        "testsrc2=size=480x270:duration=12:rate=30",
        "-f",
        "lavfi",
        "-i",
        "anoisesrc=duration=12:seed=17:amplitude=0.15:color=pink",
    )
    static = make("still", "-f", "lavfi", "-i", "color=black:size=320x180:duration=6:rate=30")
    cuts = {}
    for name, start, duration, extra in [
        ("early", 0, 5, []),
        ("late", 7, 5, ["-af", "volume=0:enable='between(t,1,3)'"]),
        ("voice", 7.5, 3, []),
        ("odd", 4.17, 5, []),
        ("muted", 4.17, 5, ["-an"]),
        ("silent", 0, 12, ["-an"]),
    ]:
        cut = make(
            name, "-ss", str(start), "-i", movie, "-t", str(duration), "-vf", "scale=320:180", *extra
        )
        # The 4.17 s trim starts between frames. FFprobe reports only 149
        # frames (4.966667 s) at 30 fps even if audio fills the requested 5 s.
        cuts[name] = fingerprint(cut, probe(cut)["duration"])
    cuts.update(full=fingerprint(movie, 12), static=fingerprint(static, 6))
    return cuts


def test_reencoded_excerpts_muting_and_rescue(videos):
    full = videos["full"]
    early = match(full, videos["early"])
    late, reverse = compare(full, videos["late"])
    report = coverage(12, {"first": early, "last": late})
    assert [s["kind"] for s in report] == ["covered", "unique", "covered", "audio", "covered"]
    assert [s["start"] for s in report] == pytest.approx([0, 5, 7, 8, 10], abs=0.25)
    assert ranges(coverage(5, {"full": reverse})) == [(0, 5, "covered")]
    rescued = coverage(12, {"first": early, "last": late, "voice": match(full, videos["voice"])})
    assert [s["kind"] for s in rescued if s["kind"] != "covered"] == ["unique"]


@pytest.mark.parametrize(
    "original,cut,kind",
    [("full", "odd", "covered"), ("full", "muted", "audio"), ("silent", "muted", "covered")],
)
def test_off_grid_alignment(videos, original, cut, kind):
    left, right = compare(videos[original], videos[cut])
    spans = coverage(12, {"trim": left})
    assert [s["kind"] for s in spans] == ["unique", kind, "unique"]
    assert [spans[1]["start"], spans[1]["end"]] == pytest.approx([4.17, 9.17], abs=0.1)
    duration = videos[cut].duration
    assert ranges(coverage(duration, {"source": right})) == [(0, duration, "covered")]


def test_static_and_unrelated_footage_do_not_imply_a_match(videos):
    assert match(videos["full"], videos["static"]) == []
    assert match(videos["static"], videos["static"]) == []
