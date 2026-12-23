"""Preview the consequences of a set of exclusions before selecting compression levels."""

from . import matching, optimizer


def validate(items, ids):
    if set(ids) - {v["id"] for v in items}:
        raise ValueError("Unknown video. Refresh the library and try again.")


def review(items, matches, remove):
    validate(items, remove)
    removed = set(remove)
    files, risk = {}, []
    # The most detailed copy owns a shared gap in the reel. Only directly matched
    # picture + sound from an earlier at-risk interval can suppress a repeat.
    ordered = sorted(
        (v for v in items if v["id"] in removed),
        key=lambda v: (-v["width"] * v["height"], -v["size"] / v["duration"], -v["duration"], v["id"]),
    )
    for video in ordered:
        ident = video["id"]
        sources = matches.get(ident, {})
        direct = {k: ms for k, ms in sources.items() if k not in removed}
        parts = matching.coverage(video["duration"], direct)
        for earlier, segments in files.items():
            for m in sources.get(earlier, []):
                if not m["audio"] or m["other_end"] <= m["other_start"]:
                    continue
                ratio = (m["end"] - m["start"]) / (m["other_end"] - m["other_start"])
                for seg in segments:
                    if seg["kind"] not in ("unique", "audio"):
                        continue
                    lo = m["start"] + (max(seg["start"], m["other_start"]) - m["other_start"]) * ratio
                    hi = m["start"] + (min(seg["end"], m["other_end"]) - m["other_start"]) * ratio
                    if hi <= lo:
                        continue
                    split = []
                    for p in parts:
                        start, end = max(lo, p["start"]), min(hi, p["end"])
                        if p["kind"] not in ("unique", "audio") or end - start < 0.005:
                            split.append(p)
                            continue
                        if start > p["start"] + 0.001:
                            split.append({**p, "end": start})
                        split.append(
                            dict(
                                start=start,
                                end=end,
                                source=earlier,
                                kind="shared",
                                other_start=m["other_start"] + (start - m["start"]) / ratio,
                                via=seg["key"],
                            )
                        )
                        if p["end"] > end + 0.001:
                            split.append(
                                {
                                    **p,
                                    "start": end,
                                    "other_start": None
                                    if p["other_start"] is None
                                    else p["other_start"] + end - p["start"],
                                }
                            )
                    parts = split
        for p in parts:
            if p["kind"] in ("unique", "audio"):
                p.update(
                    id=ident, key=f"{ident}-{round(p['start'] * 1000000)}-{round(p['end'] * 1000000)}"
                )
                risk.append(p)
        files[ident] = parts
    return dict(
        files=files,
        risk=risk,
        duration=sum(p["end"] - p["start"] for p in risk),
        removedBytes=sum(v["size"] for v in ordered),
    )


def plan(items, target, protected, remove, rescues):
    """Apply the target to the whole export, including the exact cost of rescued clips."""
    validate(items, [*protected, *remove])
    if set(protected) & set(remove):
        raise ValueError("A protected video must stay in the library.")
    space = sum(v["size"] for v in items)
    net = sum(v["size"] for v in items if v["id"] in remove) - sum(p["size"] for p in rescues)
    candidates = {v["id"]: v["options"] for v in items if v["id"] not in remove}
    result = (
        optimizer.choose(candidates, max(0, target - net), set(protected))
        if candidates
        else dict(saved=0, maximum=0, choices={})
    )
    saved = result["saved"] + net
    return dict(
        choices=result["choices"],
        target=target,
        saved=saved,
        maximum=result["maximum"] + net,
        feasible=saved >= target,
        total=space,
        output=space - saved,
        rescues=rescues,
    )
