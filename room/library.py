"""Isolated collection of original copies, measured variants and rescued clips."""

import hashlib
import itertools
import json
import logging
import os
import re
import secrets
import shutil
import subprocess
import threading
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from tempfile import TemporaryDirectory

from . import matching, media, plans

ROOT = Path(__file__).resolve().parents[1]
CACHE = Path(os.environ.get("MAKEROOM_CACHE", ROOT / ".cache")).resolve()
log = logging.getLogger(__name__)
CRFS = (24, 29, 34)
EXTENSIONS = {".mp4", ".webm", ".mov", ".m4v", ".mkv", ".avi", ".3gp", ".ts", ".mts", ".mpg", ".mpeg"}
STAGES = ("Reading videos", "Finding matching moments", "Comparing footage", "Measuring compression")
tasks = ThreadPoolExecutor(max_workers=2, thread_name_prefix="library")


def clean_name(name):
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name).strip(". ")
    suffix = Path(name).suffix
    if suffix.lower() not in EXTENSIONS:
        raise ValueError("Choose a video file such as MP4, MOV or WebM.")
    return Path(name).stem.encode()[:156].decode(errors="ignore") + suffix


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def source_args(src):
    return [
        "-protocol_whitelist",
        "file",
        "-format_whitelist",
        "mov,matroska,webm,avi,flv,mpegts,mpeg,asf,ogg",
        "-threads",
        "2",
        "-i",
        str(src),
    ]


def render(args, output, timeout=300):
    with TemporaryDirectory(dir=output.parent) as tmp:
        working = Path(tmp) / output.name
        cmd = [
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-xerror",
            "-filter_threads",
            "2",
            *args,
            "-threads",
            "2",
            str(working),
        ]
        try:
            subprocess.run(cmd, capture_output=True, check=True, timeout=timeout)
            if not working.is_file() or not working.stat().st_size:
                raise ValueError("Unable to render this clip.")
            working.replace(output)
        except (subprocess.SubprocessError, OSError) as exc:
            raise ValueError("Unable to render this clip. Keep the full video instead.") from exc


class Library:
    def __init__(self, root: Path, demo=False):
        self.id = secrets.token_urlsafe(20)
        self.root = root
        self.demo = demo
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.state = "draft"
        self.stage = 0
        self.fraction = 0
        self.message = ""
        self.error = ""
        self.items = []
        self.matches = {}
        self.warnings = []
        self.files = {}
        self.lock = threading.RLock()
        self.cancelled = threading.Event()
        self.busy = False

    def snapshot(self):
        return dict(
            id=self.id,
            demo=self.demo,
            state=self.state,
            step=self.stage,
            phase=STAGES[self.stage],
            progress=round(100 * self.fraction),
            message=self.message,
            error=self.error,
            warnings=list(self.warnings),
            items=list(self.items),
        )

    def register(self, src: Path, name: str, sha: str):
        ident = f"v{len(self.items) + 1}"
        info = media.probe(src)
        orig = dict(crf=0, size=info["size"], quality=1.0, worst=0.0, key=ident)
        self.files[ident] = src
        self.items.append(
            dict(
                **info,
                id=ident,
                name=clean_name(name),
                sha=sha,
                options=[orig],
                thumb=None,
                preview=ident,
                overlap=0.0,
            )
        )
        return ident

    def get(self, ident):
        return next(x for x in self.items if x["id"] == ident)

    def start(self):
        if self.state != "draft" or self.busy:
            raise ValueError("Import already in progress.")
        if not self.items:
            raise ValueError("Choose at least one video.")
        self.state = "working"
        tasks.submit(self.analyze)

    def check(self):
        if self.cancelled.is_set():
            raise InterruptedError("Cancelled")

    def prepare(self, v):
        self.check()
        src = self.files[v["id"]]
        thumb = v["id"] + "-thumb"
        jpeg = self.root / (thumb + ".jpg")
        try:
            render(
                [
                    "-ss",
                    str(min(2, v["duration"] * 0.22)),
                    *source_args(src),
                    "-map",
                    f"0:{v['index']}",
                    "-frames:v",
                    "1",
                    "-vf",
                    "scale=640:400:force_original_aspect_ratio=decrease",
                    "-q:v",
                    "3",
                ],
                jpeg,
            )
            self.files[thumb] = jpeg
            v["thumb"] = thumb
        except ValueError:
            pass
        if (
            v["codec"] not in ("h264", "vp9", "vp8", "av1")
            or src.suffix.lower() not in (".mp4", ".webm", ".mov", ".m4v")
            or any(c not in ("aac", "opus", "mp3", "vorbis") for c in v["audio_codecs"])
        ):
            key = v["id"] + "-play"
            proxy = self.root / (key + ".mp4")
            try:
                render(
                    [
                        *source_args(src),
                        "-map",
                        f"0:{v['index']}",
                        "-map",
                        "0:a:0?",
                        "-vf",
                        "scale=1280:1280:force_original_aspect_ratio=decrease:force_divisible_by=2",
                        "-c:v",
                        "libx264",
                        "-preset",
                        "veryfast",
                        "-crf",
                        "19",
                        "-pix_fmt",
                        "yuv420p",
                        "-c:a",
                        "aac",
                        "-movflags",
                        "+faststart",
                    ],
                    proxy,
                    max(300, v["duration"] * 5),
                )
                self.files[key] = proxy
                v["preview"] = key
            except ValueError:
                self.warnings.append(f"{v['name']} may not play in this browser.")

    def encode(self, v, crf):
        self.check()
        key = v["id"] + "-" + str(crf)
        dest = self.root / (key + ".mp4")
        try:
            dest.unlink(missing_ok=True)
            o = media.transcode(self.files[v["id"]], dest, v, crf)
            if o["size"] < v["size"]:
                self.files[key] = dest
                return dict(o, key=key)
            dest.unlink(missing_ok=True)
        except (ValueError, OSError) as exc:
            log.info("Skipping encode of %s at %s: %s", v["id"], crf, exc)
        return None

    def analyze(self):
        try:
            self._analyze()
            self.check()
            if self.demo:
                cache = self.root / "analysis.json"
                temps = cache.with_suffix(".tmp")
                temps.write_text(
                    json.dumps(
                        dict(
                            items=self.items,
                            matches=self.matches,
                            warnings=self.warnings,
                            files={k: str(p) for k, p in self.files.items()},
                        )
                    )
                )
                temps.replace(cache)
            self.fraction = 1
            self.state = "ready"
        except InterruptedError:
            pass
        except Exception:
            log.exception("Could not process library")
            self.error = "Analysis failed. Check the video formats and available disk space, then retry."
            self.state = "failed"
        finally:
            if self.cancelled.is_set() and not self.demo:
                shutil.rmtree(self.root, ignore_errors=True)

    def _analyze(self):
        count = len(self.items)
        self.matches = {v["id"]: {} for v in self.items}
        for i, v in enumerate(self.items):
            self.message = v["name"]
            self.prepare(v)
            self.fraction = 0.09 * (i + 1) / count
        prints = {}
        self.stage = 1
        if count > 1:
            for i, v in enumerate(self.items):
                self.check()
                self.message = v["name"]
                if v["duration"] > matching.LIMIT_SECONDS:
                    self.warnings.append(
                        f"Only the first 20 minutes of {v['name']} are checked for partial matches."
                    )
                if v["audio_count"] > 1 or v["skip_reason"].startswith("Additional tracks"):
                    self.warnings.append(
                        f"{v['name']} has extra tracks. Last Copy will only recognize exact duplicates."
                    )
                    prints[v["sha"]] = None
                if v["sha"] not in prints:
                    try:
                        prints[v["sha"]] = matching.fingerprint(self.files[v["id"]], v["duration"])
                    except Exception:
                        log.exception("Fingerprint failed")
                        self.warnings.append(
                            f"Can't check overlaps in {v['name']}. Review the original."
                        )
                        prints[v["sha"]] = None
                self.fraction = 0.09 + 0.17 * (i + 1) / count
        self.stage = 2
        pairs = count * (count - 1) // 2
        for j, (a, b) in enumerate(itertools.combinations(self.items, 2)):
            self.check()
            self.message = f"Checking pair {j + 1} of {pairs}"
            self.fraction = 0.26 + 0.09 * (j + 1) / pairs
            if a["sha"] == b["sha"]:
                ab = ba = [
                    dict(
                        start=0.0,
                        end=a["duration"],
                        other_start=0.0,
                        other_end=b["duration"],
                        audio=True,
                    )
                ]
            elif prints[a["sha"]] is None or prints[b["sha"]] is None:
                continue
            else:
                try:
                    ab, ba = matching.compare(prints[a["sha"]], prints[b["sha"]])
                except Exception:
                    log.exception("Comparison unavailable")
                    self.warnings.append(f"Check {a['name']} and {b['name']} manually.")
                    continue
            if ab:
                self.matches[a["id"]][b["id"]] = ab
            if ba:
                self.matches[b["id"]][a["id"]] = ba
        prints.clear()
        for v in self.items:
            regions = matching.coverage(v["duration"], self.matches[v["id"]])
            v["overlap"] = sum(m["end"] - m["start"] for m in regions if m["kind"] != "unique")
        self.stage = 3
        self.fraction = 0.35
        jobs = [(v, q) for v in self.items if not v["skip_reason"] for q in CRFS]
        self.message = "Testing video sizes"
        with ThreadPoolExecutor(max_workers=2) as pool:
            futures = {pool.submit(self.encode, v, q): v for v, q in jobs}
            for i, f in enumerate(as_completed(futures)):
                self.check()
                v = futures[f]
                result = f.result()
                if result:
                    v["options"] = [*v["options"], result]
                self.message = f"Measured {i + 1} of {len(jobs)} versions"
                self.fraction = 0.35 + 0.64 * (i + 1) / len(jobs)
        for v in self.items:
            v["options"].sort(key=lambda x: x["crf"])
            if len(v["options"]) == 1 and not v["skip_reason"]:
                v["skip_reason"] = "No smaller verified output. Keeping this original."

    def review(self, remove):
        return plans.review(self.items, self.matches, remove)

    def rescue(self, p):
        v = self.get(p["id"])
        start, end = p["start"], p["end"]
        if start <= 0.001 and end >= v["duration"] - 0.001:
            return dict(key=v["id"], name=v["name"], size=v["size"], id=v["id"], start=start, end=end)
        if v["hdr"] or v["audio_count"] > 1:
            raise ValueError("Keep this original to preserve its HDR or multiple audio tracks.")
        key = "rescue-" + p["key"]
        dest = self.root / (key + ".mp4")
        if key not in self.files:
            if not dest.is_file():
                render(
                    [
                        "-ss",
                        str(start),
                        *source_args(self.files[v["id"]]),
                        "-t",
                        str(end - start),
                        "-map",
                        f"0:{v['index']}",
                        "-map",
                        "0:a:0?",
                        "-c:v",
                        "libx264",
                        "-crf",
                        "17",
                        "-vf",
                        "pad=ceil(iw/2)*2:ceil(ih/2)*2",
                        "-pix_fmt",
                        "yuv420p",
                        "-preset",
                        "veryfast",
                        "-c:a",
                        "aac",
                        "-b:a",
                        "192k",
                        "-movflags",
                        "+faststart",
                    ],
                    dest,
                    max(240, 5 * (end - start)),
                )
            info = media.probe(dest)
            if (
                abs(info["duration"] - (end - start)) > max(0.15, 2 / max(v["fps"], 1))
                or info["audio"] != v["audio"]
            ):
                dest.unlink(missing_ok=True)
                raise ValueError("Could not verify the rescued clip. Keep the full video instead.")
            self.files[key] = dest
        name = f"{Path(v['name']).stem} - {start:.2f} to {end:.2f}s.mp4"
        return dict(key=key, name=name, size=dest.stat().st_size, id=v["id"], start=start, end=end)

    def make_plan(self, target, protected, remove, keep):
        with self.lock:
            review = self.review(remove)
            if set(keep) - {p["key"] for p in review["risk"]}:
                raise ValueError("This selection has changed. Review the clips again.")
            rescues = [self.rescue(p) for p in review["risk"] if p["key"] in keep]
            output = plans.plan(self.items, target, protected, remove, rescues)
            entries = []
            for v in self.items:
                if v["id"] not in output["choices"]:
                    continue
                o = v["options"][output["choices"][v["id"]]]
                name = Path(v["name"]).with_suffix(".mp4").name if o["crf"] else v["name"]
                entries.append(
                    dict(
                        name=name,
                        key=o["key"],
                        size=o["size"],
                        type="smaller" if o["crf"] else "original",
                    )
                )
            entries += [
                dict(name=r["name"], key=r["key"], size=r["size"], type="rescue") for r in rescues
            ]
            used = set()
            for e in entries:
                original = Path(e["name"])
                n = 1
                while e["name"].casefold() in used:
                    n += 1
                    e["name"] = f"{original.stem} ({n}){original.suffix}"
                used.add(e["name"].casefold())
            return dict(**output, entries=entries)


def demo_library():
    paths = sorted((ROOT / "demo").glob("*.mp4"))
    if not paths:
        raise ValueError("The sample videos are unavailable.")
    version = hashlib.sha256()
    for p in paths + [Path(__file__), ROOT / "room" / "media.py", ROOT / "room" / "matching.py"]:
        version.update((p.name + digest(p)).encode())
    lib = Library(CACHE / "demo" / version.hexdigest()[:16], True)
    cache = lib.root / "analysis.json"
    if cache.is_file():
        saved = json.loads(cache.read_text())
        if all(Path(p).is_file() for p in saved["files"].values()):
            lib.files = {k: Path(p) for k, p in saved["files"].items()}
            lib.items = saved["items"]
            lib.matches = saved["matches"]
            lib.warnings = saved["warnings"]
            lib.state = "ready"
            lib.fraction = 1
            return lib
    for p in paths:
        lib.register(p, p.name, digest(p))
    lib.start()
    return lib
