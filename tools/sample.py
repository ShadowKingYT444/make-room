"""Rebuild the sample MP4s from local Wikimedia Commons sources.

Download the original WebM files linked in demo/credits.md, retaining their
Wikimedia filenames. Then run

    python tools/sample.py /path/to/webm-files /path/to/new-output

No network requests are made. Existing output files are never replaced.
"""

import argparse
import subprocess
from pathlib import Path
from urllib.parse import quote

COAST = "Aerial_view_of_sand_beach._Top_view_sea_waves._Drone_footage.webm"
ALPS = "Aerial_views_of_the_Swiss_Alps.webm"
FALLS = "Diving_Vøringsfossen_waterfall_by_drone.webm"
SURF = (
    "anoisesrc=c=pink:r=48000:a=0.72:s=403:d=12,highpass=f=110,lowpass=f=6500,"
    "aeval=val(0)*(0.42+0.34*sin(2*PI*t/4.2+0.6)+0.16*sin(2*PI*t/11)),"
    "afade=t=in:d=0.3,afade=t=out:st=11.5:d=0.5"
)
SIZE = "fps=24,scale=960:540:flags=lanczos,"
COLOR = "eq=saturation=1.32:contrast=1.025:gamma=1.07,format=yuv420p"


def run(*args):
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-n", *map(str, args)], check=True)


def video_options(title, author, source, crf, threads, sound=False):
    link = "https://commons.wikimedia.org/wiki/File:" + quote(source)
    note = "Excerpt with synthesized surf sound." if sound else "Silent excerpt."
    return [
        "-c:v",
        "libx264",
        "-preset",
        "fast",
        "-threads",
        threads,
        "-crf",
        crf,
        "-movflags",
        "+faststart",
        "-metadata",
        f"title={title}",
        "-metadata",
        f"artist={author}",
        "-metadata",
        f"comment=CC BY 3.0. {note} {link}",
    ]


def generate(src: Path, out: Path):
    for name in (COAST, ALPS, FALLS):
        if not (src / name).is_file():
            raise FileNotFoundError(src / name)
    out.mkdir(parents=True, exist_ok=True)
    lead = out / "Aqua Coast.mp4"
    run(
        "-threads",
        3,
        "-i",
        src / COAST,
        "-f",
        "lavfi",
        "-i",
        SURF,
        "-t",
        12,
        "-map",
        "0:v:0",
        "-map",
        "1:a:0",
        "-map_metadata",
        -1,
        "-vf",
        SIZE + "eq=saturation=1.17,format=yuv420p",
        *video_options(lead.stem, "Nature video, HD - 4K", COAST, 17, 3, sound=True),
        "-c:a",
        "aac",
        "-ar",
        48000,
        "-b:a",
        "128k",
        lead,
    )
    for part, start, audio in (
        ("Opening", 0, "anull"),
        ("Ending", 7, "volume=0:enable='between(t,2,4)'"),
    ):
        title = f"Coast - {part}"
        run(
            "-threads",
            2,
            "-ss",
            start,
            "-i",
            lead,
            "-t",
            5,
            "-af",
            audio,
            "-vf",
            "format=yuv420p",
            "-c:v",
            "libx264",
            "-threads",
            3,
            "-crf",
            22,
            "-preset",
            "fast",
            "-c:a",
            "aac",
            "-ar",
            48000,
            "-b:a",
            "96k",
            "-movflags",
            "+faststart",
            "-metadata",
            f"title={title}",
            out / f"{title}.mp4",
        )
    for name, title, author, start, duration, crf in (
        (ALPS, "Swiss Ascent", "anotherview", 4, 8, 17),
        (FALLS, "Waterfall Dive", "Marius Arnesen", 5, 6, 20),
    ):
        run(
            "-threads",
            4,
            "-i",
            src / name,
            "-ss",
            start,
            "-t",
            duration,
            "-map",
            "0:v:0",
            "-map_metadata",
            -1,
            "-an",
            "-vf",
            SIZE + COLOR,
            *video_options(title, author, name, crf, 4),
            out / f"{title}.mp4",
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    options = parser.parse_args()
    generate(options.source, options.output)
