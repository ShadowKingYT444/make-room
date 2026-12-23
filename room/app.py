"""Local web service. No endpoint takes a filesystem path or changes an original."""

from __future__ import annotations

import hashlib
import mimetypes
import os
import secrets
import shutil
import zipfile
from contextlib import asynccontextmanager
from pathlib import Path
from tempfile import mkdtemp

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool
from starlette.middleware.trustedhost import TrustedHostMiddleware

from .library import CACHE, ROOT, Library, clean_name, demo_library, digest

libraries: dict[str, Library] = {}
DOWNLOADS = Path(os.environ.get("MAKEROOM_EXPORTS", Path.home() / "Downloads"))


def discard(lib: Library):
    libraries.pop(lib.id, None)
    if not lib.demo:
        lib.cancelled.set()
        if lib.state != "working":
            with lib.lock:
                shutil.rmtree(lib.root, ignore_errors=True)


@asynccontextmanager
async def lifespan(app):
    CACHE.mkdir(mode=0o700, parents=True, exist_ok=True)
    app.state.demo = demo_library()
    libraries[app.state.demo.id] = app.state.demo
    yield
    for lib in list(libraries.values()):
        discard(lib)


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
app.add_middleware(
    TrustedHostMiddleware, allowed_hosts=["localhost", "127.0.0.1", "[::1]", "testserver"]
)


@app.middleware("http")
async def local_only(request: Request, call_next):
    if request.url.path.startswith("/api/"):
        if request.method not in ("GET", "HEAD") and request.headers.get("x-make-room") != "1":
            return JSONResponse({"detail": "Request must come from Make Room."}, 403)
        if request.headers.get("sec-fetch-site") == "cross-site":
            return JSONResponse({"detail": "Open Make Room directly."}, 403)
    response = await call_next(request)
    response.headers["Referrer-Policy"] = "no-referrer"
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["X-Frame-Options"] = "DENY"
    if request.url.path.startswith("/api/"):
        response.headers["Cache-Control"] = "private, no-store"
    return response


@app.exception_handler(ValueError)
async def bad_input(request, exc):
    return JSONResponse({"detail": str(exc)}, status_code=400)


def get(uid, ready=False):
    lib = libraries.get(uid)
    if lib is None:
        raise HTTPException(404, "Library closed. Choose your videos again.")
    if ready and lib.state != "ready":
        raise HTTPException(409, "Wait until analysis is complete.")
    return lib


class Selection(BaseModel):
    remove: list[str] = Field(default_factory=list)


class Plan(Selection):
    target: int = Field(ge=0)
    protected: list[str] = Field(default_factory=list)
    keep: list[str] = Field(default_factory=list)


@app.get("/api/demo")
def demo():
    return app.state.demo.snapshot()


@app.get("/api/credits")
def credits():
    return FileResponse(ROOT / "demo" / "credits.md", media_type="text/plain")


@app.post("/api/jobs")
def new():
    lib = Library(Path(mkdtemp(dir=CACHE, prefix="session-")))
    libraries[lib.id] = lib
    return lib.snapshot()


@app.get("/api/jobs/{uid}")
def snapshot(uid: str):
    return get(uid).snapshot()


@app.delete("/api/jobs/{uid}")
def close(uid: str):
    lib = get(uid)
    if lib.demo:
        raise ValueError("The sample library is read-only.")
    discard(lib)
    return {"closed": True}


@app.put("/api/jobs/{uid}/upload")
async def upload(uid: str, name: str, request: Request):
    lib = get(uid)
    if lib.demo or lib.busy or lib.state != "draft":
        raise ValueError("Choose a new library first.")
    name = clean_name(name)
    path = lib.root / (secrets.token_hex(12) + Path(name).suffix.lower())
    available = shutil.disk_usage(lib.root).free - 100_000_000
    h = hashlib.sha256()
    lib.busy = True
    try:
        with path.open("xb") as out:
            async for chunk in request.stream():
                available -= len(chunk)
                if available < 0:
                    raise ValueError("Not enough space on this computer to import the video.")
                h.update(chunk)
                out.write(chunk)
        if path.stat().st_size == 0:
            raise ValueError("The selected file is empty.")
        try:
            ident = await run_in_threadpool(lib.register, path, name, h.hexdigest())
        except ValueError:
            raise ValueError(f"Cannot read {name}. Choose a playable video.") from None
        return {"id": ident}
    finally:
        if path not in lib.files.values():
            path.unlink(missing_ok=True)
        lib.busy = False


@app.post("/api/jobs/{uid}/analyze")
def analyze(uid: str):
    lib = get(uid)
    with lib.lock:
        lib.start()
    return lib.snapshot()


@app.get("/api/jobs/{uid}/media/{key}")
def asset(uid: str, key: str, download: str | None = None):
    lib = get(uid)
    path = lib.files.get(key)
    if not path or not path.is_file():
        raise HTTPException(404, "File unavailable.")
    if key.startswith("zip-"):
        return FileResponse(path, media_type="application/zip", filename="Make Room.zip")
    mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
    if path.suffix.lower() in [".mov", ".m4v", ".mp4"]:
        mime = "video/mp4"
    return FileResponse(path, media_type=mime, filename=clean_name(download) if download else None)


@app.post("/api/jobs/{uid}/review")
def review(uid: str, body: Selection):
    return get(uid, True).review(body.remove)


@app.post("/api/jobs/{uid}/plan")
def make_plan(uid: str, body: Plan):
    return get(uid, True).make_plan(**body.model_dump())


def exportable(lib, body):
    result = lib.make_plan(**body.model_dump())
    if not result["entries"]:
        raise ValueError("Add a video or a rescued moment to export.")
    return result


@app.post("/api/jobs/{uid}/save")
def save(uid: str, body: Plan):
    lib = get(uid, True)
    return write_folder(lib, exportable(lib, body))


@app.post("/api/jobs/{uid}/backup")
def backup(uid: str):
    lib = get(uid, True)
    # A zero target and no exclusions selects every original, including
    # those replaced by a rescue in the user's current plan.
    return write_folder(lib, exportable(lib, Plan(target=0)), verify=True)


def write_folder(lib, result, verify=False):
    dest = None
    try:
        DOWNLOADS.mkdir(parents=True, exist_ok=True)
        if result["output"] + 1_000_000 > shutil.disk_usage(DOWNLOADS).free:
            raise ValueError("Not enough storage on this computer.")
        prefix = "Make Room originals - " if verify else "Make Room - "
        dest = Path(mkdtemp(prefix=prefix, dir=DOWNLOADS))
        with lib.lock:
            for entry in result["entries"]:
                target = dest / entry["name"]
                shutil.copyfile(lib.files[entry["key"]], target)
                if target.stat().st_size != entry["size"]:
                    raise OSError("Incomplete export")
                if verify and digest(target) != lib.get(entry["key"])["sha"]:
                    raise OSError("Failed to verify backup")
            if lib.demo:
                shutil.copyfile(ROOT / "demo" / "credits.md", dest / "credits.md")
    except OSError as exc:
        if dest:
            shutil.rmtree(dest, ignore_errors=True)
        if verify:
            raise ValueError("Could not verify the backup. Keep the originals and try again.") from exc
        raise ValueError("Could not write to Downloads on this computer.") from exc
    return {"folder": str(dest), "verified": verify, "count": len(result["entries"])}


@app.post("/api/jobs/{uid}/export")
def export(uid: str, body: Plan):
    lib = get(uid, True)
    result = exportable(lib, body)
    # A download link lets the browser stream a large ZIP directly to disk.
    signature = hashlib.sha256(repr(result["entries"]).encode()).hexdigest()[:32]
    key = "zip-" + signature
    dest = lib.root / (key + ".zip")
    with lib.lock:
        if key in lib.files and dest.is_file():
            return {"key": key}
        if result["output"] + 1_000_000 > shutil.disk_usage(lib.root).free:
            raise ValueError("Not enough space for the ZIP. Download individual videos instead.")
        temp = dest.with_suffix("." + secrets.token_hex(10))
        try:
            with zipfile.ZipFile(temp, "x", compression=zipfile.ZIP_STORED) as archive:
                for file in result["entries"]:
                    archive.write(lib.files[file["key"]], file["name"])
                if lib.demo:
                    archive.write(ROOT / "demo" / "credits.md", "credits.md")
            temp.replace(dest)
            lib.files[key] = dest
        finally:
            temp.unlink(missing_ok=True)
    return {"key": key}


dist = ROOT / "dist"
if dist.is_dir():
    app.mount("/", StaticFiles(directory=dist, html=True))
