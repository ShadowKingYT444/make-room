from itertools import product
from random import Random

from room.optimizer import choose


def index_choices(rows, target, protected):
    result = choose(rows, target, protected)
    selected = result["choices"]
    assert set(selected) == set(rows)
    assert all(selected[name] == 0 for name in protected if name in rows)
    original_size = sum(row[0]["size"] for row in rows.values())
    current = [row[selected[name]] for name, row in rows.items()]
    assert result["saved"] == original_size - sum(item["size"] for item in current)
    candidates = list(product(*(row[:1] if name in protected else row for name, row in rows.items())))
    maximum = original_size - min(sum(item["size"] for item in c) for c in candidates)
    assert result["maximum"] == maximum
    assert result["feasible"] is (target <= maximum)

    def score(c):
        return min(item["quality"] for item in c), round(sum(item["quality"] for item in c), 8)

    assert score(current) == max(
        score(c)
        for c in candidates
        if original_size - sum(item["size"] for item in c) >= min(target, maximum)
    )
    return selected


def test_avoid_quality_cliff_and_reallocate_on_pin():
    rows = {
        "a": [{"size": 200, "quality": 1}, {"size": 100, "quality": 0.7}],
        "b": [{"size": 100, "quality": 1}, {"size": 40, "quality": 0.8}],
        "c": [{"size": 100, "quality": 1}, {"size": 60, "quality": 0.8}],
    }
    assert index_choices(rows, 100, set()) == {"a": 0, "b": 1, "c": 1}
    assert index_choices(rows, 100, {"b"}) == {"a": 1, "b": 0, "c": 0}
    assert index_choices(rows, 101, {"b", "c"}) == {"a": 1, "b": 0, "c": 0}
    assert index_choices(rows, 0, set()) == dict.fromkeys(rows, 0)
    assert index_choices(rows, 1, set(rows)) == dict.fromkeys(rows, 0)


def test_skip_bigger_files_and_keep_integer_bytes():
    n = 2**40
    rows = {
        "a": [{"size": n, "quality": 1}, {"size": n - 1, "quality": 0.9}],
        "b": [
            {"size": n, "quality": 1},
            {"size": n + 1, "quality": 0.99},
            {"size": n - 3, "quality": 0.8},
        ],
    }
    assert index_choices(rows, 4, set()) == {"a": 1, "b": 2}
    assert choose({}, 1, set()) == {"choices": {}, "saved": 0, "maximum": 0, "feasible": False}


def test_matches_exhaustive_search():
    rng = Random(2377)
    for _ in range(60):
        rows = {
            str(i): [{"size": 100, "quality": 1.0}]
            + [{"size": rng.randrange(15, 121), "quality": rng.randint(50, 99) / 100} for _ in range(3)]
            for i in range(5)
        }
        index_choices(rows, rng.randrange(0, 301), {str(rng.randrange(7))})


def test_wide_pareto_frontier_uses_sparse_solver():
    # All 16,384 combinations of the smaller clips trade more bytes for
    # better quality. Once the big file is shrunk, one byte is still needed.
    rows = {
        "big": [{"size": 2**20 + 10, "quality": 1}, {"size": 10, "quality": 0.8}],
        **{
            str(i): [
                {"size": 10 + 2**i, "quality": 1},
                {"size": 10, "quality": 1 - 0.00002 * 2**i},
            ]
            for i in range(14)
        },
    }
    result = choose(rows, 2**20 + 1, set())
    assert result["saved"] == 2**20 + 1
    assert {key for key, value in result["choices"].items() if value} == {"big", "0"}
