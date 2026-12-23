"""Plan a collection under an exact byte cap using measured, per-video alternatives."""

from __future__ import annotations

from bisect import bisect_left
from typing import NamedTuple


class _Choice(NamedTuple):
    size: int
    quality: float
    index: int


def _nondominated(row, locked):
    # For each possible cost keep just the best quality. A larger copy must
    # have strictly better quality to justify the extra storage.
    if not row:
        raise ValueError("Each video needs an original.")
    choices = [
        _Choice(int(c["size"]), float(c["quality"]), i) for i, c in enumerate(row[:1] if locked else row)
    ]
    best = []
    for choice in sorted(choices, key=lambda item: (item.size, -item.quality)):
        if not best or choice.quality > best[-1].quality:
            best.append(choice)
    return best


def _at_quality(row, floor):
    return row[bisect_left(row, floor, key=lambda c: c.quality)]


def _large_plan(groups, extra):
    """Sparse multiple-choice knapsack for collections with a wide Pareto frontier."""
    import numpy as np
    from scipy.optimize import Bounds, LinearConstraint, milp
    from scipy.sparse import coo_matrix

    # Use byte deltas so even multi-GB originals don't offset tiny marginal costs.
    count = len(groups)
    memberships = np.repeat(np.arange(count), [len(group) for group in groups])
    costs = [c.size - group[0].size for group in groups for c in group]
    gains = [(c.quality - group[0].quality) * 1e6 for group in groups for c in group]
    n = len(costs)
    matrix = coo_matrix(
        (
            np.r_[np.ones(n), costs],
            (np.r_[memberships, np.full(n, count)], np.tile(np.arange(n), 2)),
        ),
        shape=(count + 1, n),
    )
    constraint = LinearConstraint(matrix, np.r_[np.ones(count), 0], np.r_[np.ones(count), extra])
    result = milp(
        -np.array(gains),
        integrality=1,
        bounds=Bounds(0, 1),
        constraints=constraint,
        options={"mip_rel_gap": 0.0},
    )
    if not result.success:
        raise ValueError("Cannot optimize this collection.")
    selected = [c for c, selected in zip((c for g in groups for c in g), result.x) if selected > 0.5]
    # Validate byte counts in Python integer arithmetic after a floating-point solver.
    if len(selected) != count or sum(c.size - g[0].size for g, c in zip(groups, selected)) > extra:
        raise ValueError("Cannot verify the requested byte target.")
    return selected


def _allocate(groups, extra):
    # Each group starts at its smallest allowed file. Spend the remaining
    # bytes on quality improvements, pruning dominated partial allocations.
    frontier = [(0, 0.0, ())]
    for group in groups:
        if len(frontier) * len(group) > 5000:
            return _large_plan(groups, extra)
        updates = {}
        for used, score, previous in frontier:
            for c in group:
                cost = used + c.size - group[0].size
                if cost > extra:
                    break
                gain = score + c.quality
                if cost not in updates or gain > updates[cost][0]:
                    updates[cost] = (gain, (previous, c))
        frontier = []
        for cost, (gain, path) in sorted(updates.items()):
            if not frontier or gain > frontier[-1][1]:
                frontier.append((cost, gain, path))
    path = frontier[-1][2]
    selected = []
    while path:
        path, c = path
        selected.append(c)
    return selected[::-1]


def choose(options: dict[str, list[dict]], target: int, protected: set[str]) -> dict:
    """Maximize worst clip quality, then total quality, saving at least target bytes.

    Index zero is the original. Unattainable requests produce the maximum
    possible savings with the pins respected. A zero request keeps all originals.
    """
    rows = {k: _nondominated(row, k in protected) for k, row in options.items()}
    total = sum(int(row[0]["size"]) for row in options.values())
    maximum = total - sum(row[0].size for row in rows.values())
    result = {
        "choices": dict.fromkeys(options, 0),
        "maximum": maximum,
        "saved": 0,
        "feasible": target <= maximum,
    }
    if target <= 0 or maximum == 0:
        return result

    budget = total - min(target, maximum)
    # At a fixed floor the cheapest qualifying choice for each clip is
    # independent. Binary search the highest floor that fits all of them.
    levels = sorted({c.quality for row in rows.values() for c in row})
    low, high = 0, len(levels)
    while high - low > 1:
        mid = (low + high) // 2
        if sum(_at_quality(row, levels[mid]).size for row in rows.values()) <= budget:
            low = mid
        else:
            high = mid
    floor = levels[low]
    best = {k: _at_quality(row, floor) for k, row in rows.items()}
    extra = budget - sum(c.size for c in best.values())
    flexible = {}
    for k, row in rows.items():
        allowed = [c for c in row if c.quality >= floor and c.size <= best[k].size + extra]
        if len(allowed) > 1:
            flexible[k] = allowed
    best.update(zip(flexible, _allocate(list(flexible.values()), extra)))
    result["choices"] = {k: c.index for k, c in best.items()}
    result["saved"] = total - sum(c.size for c in best.values())
    return result
