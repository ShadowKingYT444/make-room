// This grammar names only supported planning operations. A leftover qualifier
// is a reason to ask for clarification, never a reason to widen the search.
export type Goal = {
  action: "space" | "repeats" | "duplicates" | "last" | "browse" | "protected" | "help";
  target?: number;
  sort?: "largest" | "oldest" | "smallest";
  limit?: number;
  filter?: "screen" | "camera";
  before?: number;
  preserveDays?: number;
  error?: string;
};
type Item = {
  id: string;
  name: string;
  size: number;
  duration: number;
  width: number;
  height: number;
  locked: boolean;
  taken: number;
  added: number;
  modified: number;
  made?: boolean;
};
const invalid = (
  error = "Try “Free 500 MB”, “Shrink my 3 largest videos” or “Find duplicates”.",
): Goal => ({ action: "help", error });
const day = 86400000;
const numerals: Record<string, number> = {
  one: 1,
  two: 2,
  three: 3,
  four: 4,
  five: 5,
  six: 6,
  seven: 7,
  eight: 8,
  nine: 9,
  ten: 10,
};

export function parseGoal(text: string): Goal {
  if (text.length > 240) return invalid();
  let s = text
    .normalize("NFKC")
    .trim()
    .toLowerCase()
    .replaceAll("’", "'")
    .replace(/\s+/g, " ")
    .replace(/[.!?]+$/, "")
    .trim();
  if (
    !s ||
    /^(?:help|what can you do|examples|suggestions|show commands)$/.test(s)
  )
    return { action: "help" };
  if (
    /\b(?:delet\w*|trash\w*|remov\w*|eras\w*|wipe\w*|purge\w*|destroy\w*|empty|discard\w*|permanently)\b/.test(
      s,
    )
  )
    return invalid(
      "I can prepare a plan or find duplicates. Moving originals to Trash needs your separate approval.",
    );
  if (
    /\b(?:never|not|no|except|exclude|avoid|without|skip|don'?t|only if|or|instead|under|over|up to|at most|less than|more than)\b|[-+]\s*\d+(?:[.,]\d*)?\s*[kmg]/.test(
      s,
    )
  )
    return invalid(
      "I can’t apply that condition. Pick videos manually or ask for one cleanup goal.",
    );
  s = s
    .replace(
      /\b(?:hey|hi|thanks|thank you|please|could you|can you|would you|i'd like to|i would like to|i want to|i want|i need to|i need|i would like|help me|give me|get me|get back|let's|for me|to me)\b/g,
      " ",
    )
    .replace(/\s+/g, " ")
    .trim();
  const direct = s
    .replace(
      /\b(?:do i have|are there|find|look for|locate|scan for|show me|show|check for|open|view|see|check|review|the|my|all|in my library|in my gallery|in|on|phone|video library|clips?|videos?|any|exact)\b/g,
      " ",
    )
    .replace(/\s+/g, " ")
    .trim();
  if (/^(?:repeats?|repeated moments?|re-?sends?|trims?|same moments?|similar)$/.test(direct))
    return { action: "repeats" };
  if (
    /^(?:dupes?|duplicates?|duplicate files|identical files|identical|extra copies)$/.test(
      direct,
    )
  )
    return { action: "duplicates" };
  if (
    /^(?:last ?copy|overlaps?|overlapping footage|overlapping|shared footage|what would i lose)$/.test(
      direct,
    )
  )
    return { action: "last" };
  if (
    /^(?:protected|protected files|locked|locks|favorites|favourites|protected list)$/.test(
      direct,
    )
  )
    return { action: "protected" };
  if (
    /^(?:(?:browse|pick|select|choose|import)(?: library| gallery)?|library|gallery|pick manually|choose manually|manual selection)$/.test(
      direct,
    ) ||
    (/^(?:show|open|see|view|browse|pick|choose|select|library|videos?|clips?)\b/.test(
      s,
    ) &&
      !direct)
  )
    return { action: "browse" };
  if (/^back ?up\b/.test(s))
    return invalid("I can’t back videos up. I can shrink them or find repeats.");
  if (/^(?:(?:my )?(?:phone|storage|device) is (?:almost |nearly )?full|(?:i'm |i am )?(?:out of|running out of|low on) (?:space|storage)|(?:compress|shrink) (?:all )?(?:my )?videos|make (?:all )?(?:my )?videos smaller|smaller videos|make (?:more|some) room)$/.test(s))
    return { action: "space", target: 1e9 };
  s = s.replace(/\b(?:(one|two|three|four|five|six|seven|eight|nine) )?hundred\b/g, (_, n) =>
    String(100 * (numerals[n] ?? 1)),
  );
  const goal: Goal = { action: "space" };
  s = s
    .replace(/\bhalf (?:a |one )?(?=g|m)/g, "0.5 ")
    .replace(/\ba (?=gig|meg|gb|mb)/g, "1 ")
    .replace(/\b(?:one|two|three|four|five|six|seven|eight|nine|ten)\b/g, (w) =>
      String(numerals[w]),
    );
  const before = /\bbefore\s+(\d{4})(?:-(\d{1,2})(?:-(\d{1,2}))?)?\b/.exec(s);
  if (before) {
    const y = Number(before[1]),
      m = Number(before[2] ?? 1),
      d = Number(before[3] ?? 1);
    const date = new Date(y, m - 1, d);
    if (
      date.getFullYear() !== y ||
      date.getMonth() !== m - 1 ||
      date.getDate() !== d
    )
      return invalid("Use a date like “before 2024-01-31”.");
    goal.before = date.getTime();
    s = s.replace(before[0], " ");
  }
  const age =
    /\b(?:(?:keep|protect|save) (?:the )?(?:last|past|latest|newest)|older than) (\d+) (days?|weeks?|months?|years?)\b/.exec(
      s,
    );
  if (age) {
    const days = Number(age[1]) * { d: 1, w: 7, m: 30, y: 365 }[age[2][0] as "d"];
    if (!days || days > 36500)
      return invalid("Use an age such as “older than 30 days”.");
    goal.preserveDays = days;
    s = s
      .replace(age[0], " ")
      .replace(/\band (?:my |the )?(?:favorites|favourites)\b/g, " ");
  }
  s = s
    .replace(
      /\b(?:keep|protect|preserve) (?:my |the )?(?:favorites|favourites)\b/g,
      " ",
    )
    .replace(
      /\bscreen[ _-]?(?:recording|record|capture|recorder)(s?)\b/g,
      "screen recording$1",
    );
  const amounts = [
    ...s.matchAll(
      /(?:^|\s)((?:\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d*(?:[.,]\d+)|\d+))\s*(gbs?|gigabytes?|gigs?|g|mbs?|megabytes?|megs?|m|kbs?|kilobytes?)\b/g,
    ),
  ];
  if (amounts.length > 1) return invalid("Please give one storage target.");
  if (amounts.length) {
    const [raw, amount, unit] = amounts[0];
    const n = Number(
      /^\d{1,3}(?:,\d{3})+(?:\.\d+)?$/.test(amount)
        ? amount.replaceAll(",", "")
        : amount.replace(",", "."),
    );
    goal.target = Math.round(
      n * (unit[0] === "g" ? 1e9 : unit[0] === "m" ? 1e6 : 1e3),
    );
    if (!Number.isSafeInteger(goal.target) || goal.target < 1)
      return invalid("Try a positive amount such as “500 MB”.");
    s = s.replace(raw, " ");
  }
  if (/\d[.,]\d/.test(s)) return invalid();
  s = s.replace(/[,:;]/g, " ").replace(/\s+/g, " ").trim();
  const orders = s.match(/\b(?:largest|biggest|heaviest|smallest|oldest)\b/g);
  if (orders) {
    if (orders.length > 1)
      return invalid("Pick one order, such as “3 largest videos”.");
    const first = orders[0];
    goal.sort = first === "oldest" || first === "smallest" ? first : "largest";
    s = s.replace(first, " ");
  }
  if (/\bcamera\b/.test(s) && /\bscreen\b/.test(s))
    return invalid("Choose camera videos or screen recordings.");
  const filter = /\b(screen|camera)\b/.exec(s);
  if (filter) {
    goal.filter = filter[1] as Goal["filter"];
    s = s.replace(filter[0], " ");
  }
  s = s.replace(/\s+/g, " ").trim();
  const count =
    /\b(\d+) (?=videos?\b|clips?\b|recordings?\b|files?\b)/.exec(s) ??
    (goal.sort ? /\b(\d+)$/.exec(s) : null);
  if (count) {
    goal.limit = Number(count[1]);
    if (goal.limit < 1 || goal.limit > 20)
      return invalid("Choose between one and twenty videos per batch.");
    s = s.replace(count[0], " ");
  } else if (/\b(?:video|clip|recording|file)\b/.test(s) && goal.sort)
    goal.limit = 1;
  const operation =
    /\b(?:shrink(?:ing)?|compress(?:ing)?|optimi[sz]e|reduce|make smaller|clear out|clear up|clear|recover|reclaim|make room|make space|save space|free up|free space|free storage|clean up|cleanup|clear space|quick clean|smart clean|smart plan|build (?:a )?plan|pick for me)\b/;
  const meaningful = operation.test(s) || Object.keys(goal).length > 1;
  s = s
    .replace(new RegExp(operation.source, "g"), " ")
    .replace(
      /\b(?:free|storage|space|save|videos?|clips?|recordings?|footage|files?|my|the|some|on|phone|device|of|from|and|for|in|by|using|only|just|up|more|extra|all|worth|right now|about|around|at least|smart|quick|automatically|as much as possible)\b/g,
      " ",
    )
    .trim();
  if (!meaningful || s) return invalid();
  return goal;
}

// MediaStore gives us display names rather than reliable provenance. Narrow
// explicit source requests to recognizable patterns and skip ambiguous files.
const isScreen =
  /(?:^|[^a-z])screen[ ._-]*(?:rec|capture)|^screen[-_]?(?:shotvideo|video)/i;
const isCamera =
  /^(?:(?:vid(?:eo)?|mov|pxl|img|dsc|g[hpx])[-_ ]?\d{3,}|\d{8}[_-]\d{6})/i;
const date = (v: Item) => v.taken || v.added || v.modified;

// Estimate the trial using Vault.bitrate, reserving room for copied audio.
// The native planner always makes its final decision from measured sizes.
export function chooseVideos<T extends Item>(
  items: T[],
  goal: Goal,
  free: number,
  includeBackups = false,
): T[] {
  if (
    goal.action !== "space" ||
    goal.error ||
    !Number.isFinite(free) ||
    free <= 150e6
  )
    return [];
  if (
    goal.target !== undefined &&
    (!Number.isSafeInteger(goal.target) || goal.target <= 0)
  )
    return [];
  if (
    goal.limit !== undefined &&
    (!Number.isInteger(goal.limit) || goal.limit < 1 || goal.limit > 20)
  )
    return [];
  const limit = Math.min(20, goal.limit ?? (goal.target ? 20 : 3));
  const cutoff = goal.preserveDays
    ? Date.now() - goal.preserveDays * day
    : Infinity;
  const budget = free - 150e6;
  const seen = new Set<string>();
  const rows = [];
  for (const v of items) {
    if (
      v.locked ||
      v.made ||
      !v.id ||
      seen.has(v.id) ||
      !(v.width > 0 && v.height > 0) ||
      !Number.isFinite(v.size) ||
      !Number.isFinite(v.duration) ||
      v.size <= 0 ||
      v.duration <= 0 ||
      v.size >= budget
    )
      continue;
    if (goal.before !== undefined && (!(date(v) > 0) || date(v) >= goal.before))
      continue;
    if (
      goal.preserveDays &&
      (!(date(v) > 0) || Math.max(v.taken, v.modified, v.added) >= cutoff)
    )
      continue;
    if (goal.filter === "screen" && !isScreen.test(v.name)) continue;
    if (
      goal.filter === "camera" &&
      (!isCamera.test(v.name) || isScreen.test(v.name))
    )
      continue;
    const rate = Math.min(
      45e6,
      Math.max(
        320000,
        v.width * v.height * 0.85,
        (v.size * 8 * 0.53) / v.duration,
      ),
    );
    const trial =
      (rate * v.duration) / 8 + Math.min(v.size * 0.1, 24000 * v.duration);
    if (!Number.isFinite(trial) || trial >= v.size * 0.96) continue;
    const saved = v.size - trial;
    const cost = Math.max(v.size, 2 * (trial * 1.05 + 16000));
    if (cost >= budget) continue;
    // Prefer quick encodes when two candidates could both meet the goal.
    const work = v.duration * Math.max(1, (v.width * v.height) / (1920 * 1080));
    const score =
      Math.min(saved, goal.target ?? Infinity) /
      ((6 + work) ** 0.8 * (1 + work / 180));
    rows.push({ v, score, cost, saved });
    seen.add(v.id);
  }
  type Candidate = (typeof rows)[number];
  const sort = (a: Candidate, b: Candidate) => {
    if (goal.sort === "largest") return b.v.size - a.v.size;
    if (goal.sort === "smallest") return a.v.size - b.v.size;
    if (goal.sort === "oldest")
      return (date(a.v) || Infinity) - (date(b.v) || Infinity);
    return b.score - a.score || b.saved - a.saved;
  };
  const fill = (ordered: Candidate[]) => {
    const result: T[] = [];
    let savings = 0,
      used = 0;
    for (const row of ordered) {
      // A native job stops on measured savings. Keep backups in the same
      // scope when a codec fails or the first estimate is too optimistic.
      if (
        result.length >= limit ||
        (!includeBackups && goal.target && savings >= goal.target)
      )
        break;
      if (used + row.cost >= budget) continue;
      result.push(row.v);
      used += row.cost;
      savings += row.saved;
    }
    return { result, savings };
  };
  // If a short-clip batch is too small, compare it with a capacity-first pass.
  const fast = fill(rows.sort(sort));
  if (!goal.sort && goal.target && fast.savings < goal.target) {
    // Reach the goal with the shortest footage that can, so nobody waits for a two-hour file.
    const pace = (r: Candidate) => r.saved / (3 + r.v.duration);
    const byPace = [...rows].sort((a, b) => pace(b) - pace(a));
    const bySaving = [...rows].sort((a, b) => b.saved - a.saved);
    for (const longest of [60, 180, 600, 1800])
      for (const order of [byPace, bySaving]) {
        const set = fill(order.filter((r) => r.v.duration <= longest));
        if (set.savings >= goal.target) return set.result;
      }
    const larger = fill(rows.sort((a, b) => b.saved - a.saved));
    if (larger.savings > fast.savings) return larger.result;
  }
  return fast.result;
}
