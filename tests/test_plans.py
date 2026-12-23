import pytest

from room.plans import plan, review


def fake():
    clips = []
    for name, size in [("full", 100), ("first", 50), ("last", 30)]:
        clips.append(
            dict(
                id=name,
                size=size,
                width=1280,
                height=720,
                duration=10 if name == "full" else 5,
                options=[dict(crf=0, quality=1, size=size), dict(crf=30, quality=0.93, size=size // 2)],
            )
        )
    return clips, {
        "full": {
            "first": [dict(start=0, end=5, other_start=0, other_end=5, audio=True)],
            "last": [dict(start=5, end=10, other_start=0, other_end=5, audio=False)],
        },
        "first": {"full": [dict(start=0, end=5, other_start=0, other_end=5, audio=True)]},
    }


def test_last_copy_joint_exclusion_and_separate_sound():
    clips, matches = fake()
    a = review(clips, matches, ["full"])
    assert [x["kind"] for x in a["risk"]] == ["audio"]
    b = review(clips, matches, ["full", "first"])
    assert [x["kind"] for x in b["risk"]] == ["unique", "audio"]
    assert b["duration"] == 10
    assert b["files"]["first"][0]["kind"] == "shared"


def test_pins_and_exact_accounting():
    clips, _ = fake()
    result = plan(clips, 80, ["full"], ["first"], [dict(size=20)])
    assert result["saved"] == 45 and result["maximum"] == 45 and not result["feasible"]
    assert result["output"] == 135 and result["choices"] == {"full": 0, "last": 1}
    assert plan(clips, 0, [], [], [])["saved"] == 0
    with pytest.raises(ValueError):
        plan(clips, 1, ["full"], ["full"], [])
