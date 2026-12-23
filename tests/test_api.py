import io
import subprocess
import time
import zipfile
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from room import app as service
from room.library import ROOT, digest
from room.media import probe

HEADERS = {"x-make-room": "1"}


def ready(client, path):
    end = time.monotonic() + 120
    while time.monotonic() < end:
        result = client.get(path).raise_for_status().json()
        if result["state"] != "working":
            assert result["state"] == "ready", result["error"]
            return result
        time.sleep(0.15)
    pytest.fail("Timed out waiting for analysis")


@pytest.fixture(scope="module")
def api():
    with TestClient(service.app, headers=HEADERS) as client:
        yield client, ready(client, "/api/demo")


def test_demo_and_rescue_export(api, tmp_path, monkeypatch):
    client, job = api
    root = "/api/jobs/" + job["id"]
    orig = [digest(p) for p in sorted((ROOT / "demo").glob("*.mp4"))]

    def call(route, **params):
        return client.post(root + "/" + route, json=params).raise_for_status().json()

    plain = call("plan", target=9_000_000)
    assert plain["feasible"] and plain["choices"]["v1"] > 0
    protected = call("plan", target=9_000_000, protected=["v1"])
    assert protected["feasible"] and protected["choices"]["v1"] == 0
    assert any(protected["choices"][k] > plain["choices"][k] for k in ["v2", "v3", "v4", "v5"])
    data = call("review", remove=["v1"])
    assert [(p["kind"], p["start"], p["end"]) for p in data["risk"]] == [
        ("unique", 5, 7),
        ("audio", 9, 11),
    ]
    assert call("review", remove=["v1", "v3"])["duration"] == 9
    config = {"target": 9_000_000, "remove": ["v1"], "keep": [p["key"] for p in data["risk"]]}
    result = call("plan", **config)
    assert result["feasible"] and len(result["rescues"]) == 2
    files = result["entries"]
    assert len(files) == 6
    assert result["output"] == sum(e["size"] for e in files) == result["total"] - result["saved"]
    monkeypatch.setattr(service, "DOWNLOADS", tmp_path)
    folder = Path(call("save", **config)["folder"])
    assert folder.parent == tmp_path
    backup = call("backup")
    assert backup["verified"] and backup["count"] == 5
    assert [digest(p) for p in sorted(Path(backup["folder"]).glob("*.mp4"))] == orig
    assert Path(backup["folder"]) != folder
    for rescue in result["rescues"]:
        info = probe(folder / rescue["name"])
        assert info["audio"] and info["duration"] == pytest.approx(2, abs=0.05)
    key = call("export", **config)["key"]
    response = client.get(root + "/media/" + key)
    assert response.headers["content-type"] == "application/zip"
    with zipfile.ZipFile(io.BytesIO(response.content)) as archive:
        assert archive.testzip() is None
        assert archive.namelist() == [e["name"] for e in files] + ["credits.md"]
        for e in files:
            assert (folder / e["name"]).read_bytes() == archive.read(e["name"])
    assert orig == [digest(p) for p in sorted((ROOT / "demo").glob("*.mp4"))]


def test_import_duplicates_seek_close(api, tmp_path, monkeypatch):
    client, _ = api
    monkeypatch.setattr(service, "CACHE", tmp_path)
    jid = client.post("/api/jobs").raise_for_status().json()["id"]
    root = "/api/jobs/" + jid
    content = (ROOT / "demo" / "Coast - Opening.mp4").read_bytes()
    assert client.put(root + "/upload?name=bad.mp4", content=b"not video").status_code == 400
    for _ in range(2):
        client.put(root + "/upload", params={"name": "../trip.mp4"}, content=content).raise_for_status()
    client.post(root + "/analyze").raise_for_status()
    job = ready(client, root)
    assert len(job["items"]) == 2
    assert client.get(root + "/media/v1", headers={"Range": "bytes=10-99"}).content == content[10:100]
    result = client.post(root + "/plan", json={"target": 0}).json()
    assert [e["name"] for e in result["entries"]] == ["_trip.mp4", "_trip (2).mp4"]
    assert not client.post(root + "/review", json={"remove": ["v2"]}).json()["risk"]
    assert len(client.post(root + "/review", json={"remove": ["v1", "v2"]}).json()["risk"]) == 1
    assert (
        client.post(
            root + "/plan", json={"target": 1, "remove": ["v1"], "protected": ["v1"]}
        ).status_code
        == 400
    )
    client.delete(root).raise_for_status()
    assert client.get(root).status_code == 404
    assert not list(tmp_path.iterdir())


def test_session_boundaries(api):
    client, job = api
    root = "/api/jobs/" + job["id"]
    assert client.delete(root).status_code == 400
    assert client.post(root + "/review", json={"remove": ["nope"]}).status_code == 400
    assert client.post(root + "/plan", json={"target": 0, "keep": ["unknown"]}).status_code == 400
    assert client.get(root, headers={"sec-fetch-site": "cross-site"}).status_code == 403
    assert client.post("/api/jobs", headers={"x-make-room": ""}).status_code == 403


def test_backup_never_reports_success_for_damaged_original(api, tmp_path, monkeypatch):
    client, job = api
    monkeypatch.setattr(service, "DOWNLOADS", tmp_path)
    monkeypatch.setattr(service, "digest", lambda _: "does not match")
    response = client.post("/api/jobs/" + job["id"] + "/backup")
    assert response.status_code == 400 and "verify" in response.json()["detail"]
    assert not list(tmp_path.iterdir())


def test_portrait_hevc_missing_middle(api, tmp_path):
    c, _ = api
    path = tmp_path
    if b"libx265" not in subprocess.check_output(["ffmpeg", "-hide_banner", "-encoders"]):
        pytest.skip("Optional HEVC test requires libx265")

    def ffmpeg(*args):
        subprocess.run(
            ["ffmpeg", "-nostdin", "-loglevel", "error", "-hide_banner", *map(str, args)], check=True
        )

    src = path / "Portrait – HEVC.mp4"
    ffmpeg(
        "-f",
        "lavfi",
        "-i",
        "testsrc2=s=360x640:r=30:d=6",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=800:duration=6",
        "-map",
        "0:v",
        "-map",
        "1:a",
        "-c:v",
        "libx265",
        "-x265-params",
        "pools=2:log-level=error",
        "-preset",
        "ultrafast",
        "-crf",
        15,
        "-tag:v",
        "hvc1",
        "-pix_fmt",
        "yuv420p",
        "-c:a",
        "aac",
        src,
    )
    for n, at in enumerate((0, 4)):
        ffmpeg(
            "-ss",
            at,
            "-i",
            src,
            "-t",
            "2",
            "-c:v",
            "libx264",
            "-crf",
            "19",
            "-c:a",
            "aac",
            path / ("Segment" + str(n) + ".mp4"),
        )
    root = "/api/jobs/" + c.post("/api/jobs").raise_for_status().json()["id"]
    try:
        for p in sorted(path.iterdir()):
            c.put(root + "/upload", params={"name": p.name}, content=p.read_bytes()).raise_for_status()
        c.post(root + "/analyze").raise_for_status()
        j = ready(c, root)
        v = j["items"][0]
        assert (v["codec"], v["width"], v["height"]) == ("hevc", 360, 640)
        assert v["preview"] != v["id"]
        p = path / "proxy.mp4"
        p.write_bytes(c.get(root + "/media/" + v["preview"]).raise_for_status().content)
        ffmpeg("-i", p, "-f", "null", "-")
        r = c.post(root + "/review", json={"remove": ["v1"]}).raise_for_status().json()
        assert [(a["kind"], a["start"], a["end"]) for a in r["risk"]] == [("unique", 2, 4)]
        params = {"target": 200000, "remove": ["v1"], "keep": [a["key"] for a in r["risk"]]}
        plan = c.post(root + "/plan", json=params).raise_for_status().json()
        assert plan["saved"] >= 200000
        zipkey = c.post(root + "/export", json=params).raise_for_status().json()["key"]
        zipdata = c.get(root + "/media/" + zipkey).raise_for_status().content
        z = zipfile.ZipFile(io.BytesIO(zipdata))
        for i, name in enumerate(z.namelist()):
            target = path / ("decoded" + str(i) + ".mp4")
            target.write_bytes(z.read(name))
            ffmpeg("-xerror", "-i", target, "-f", "null", "-")
        assert len(z.namelist()) == 3
    finally:
        c.delete(root).raise_for_status()
