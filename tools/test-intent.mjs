import { strict as assert } from "node:assert";
import test from "node:test";
import { parseGoal, chooseVideos } from "../web/intent.ts";

test("common commands stay local and use decimal bytes", () => {
  for (const [text, target] of [
    ["Free up 500 MB", 500e6],
    ["1gb", 1e9],
    ["Make room for .5 GB please!", 500e6],
    ["Can you save 1.5 gigs?", 1500e6],
    ["I need 1,000 megabytes of space", 1e9],
    ["Half a gig", 500e6],
    ["Free a gig by compressing my clips", 1e9],
    ["Free two GB", 2e9],
    ["free up 1,5 gigabytes", 1500e6],
  ])
    assert.deepEqual(parseGoal(text), { action: "space", target }, text);
  for (const [text, action] of [
    ["Find exact duplicates", "duplicates"],
    ["show identical files in my library", "duplicates"],
    ["show duplicate videos", "duplicates"],
    ["dupes", "duplicates"],
    ["Last Copy", "last"],
    ["check for overlaps", "last"],
    ["pick videos", "browse"],
    ["browse my library", "browse"],
    ["Show protected videos", "protected"],
    ["help", "help"],
    ["make room", "space"],
    ["smart cleanup", "space"],
  ])
    assert.deepEqual(parseGoal(text), { action }, text);
});

test("compound constraints have to be representable", () => {
  assert.deepEqual(parseGoal("shrink my 3 largest videos"), {
    action: "space",
    limit: 3,
    sort: "largest",
  });
  assert.deepEqual(parseGoal("only screen recordings"), {
    action: "space",
    filter: "screen",
  });
  assert.deepEqual(parseGoal("Compress my 2 largest screen recordings"), {
    action: "space",
    filter: "screen",
    limit: 2,
    sort: "largest",
  });
  assert.deepEqual(parseGoal("Keep the last 30 days"), {
    action: "space",
    preserveDays: 30,
  });
  assert.deepEqual(
    parseGoal("Compress the two oldest camera videos before 2024"),
    {
      action: "space",
      filter: "camera",
      sort: "oldest",
      limit: 2,
      before: new Date(2024, 0, 1).getTime(),
    },
  );
  assert.deepEqual(
    parseGoal("Free 250 MB from screen recordings older than 2 weeks"),
    { action: "space", filter: "screen", target: 250e6, preserveDays: 14 },
  );
  assert.deepEqual(parseGoal("Free 1GB, keep the last 7 days and favorites."), {
    action: "space",
    target: 1e9,
    preserveDays: 7,
  });
});

test("unsupported, ambiguous and destructive requests never broaden to all videos", () => {
  for (const text of [
    "delete 4 videos",
    "trash all duplicates",
    "free 200 MB by removing clips",
    "don’t touch camera videos",
    "shrink everything but screen recordings",
    "free 1GB or 500 MB",
    "0 mb",
    "-3 gb",
    "compress 21 videos",
    "free 2TB",
    "5",
    "only vacation videos",
    "camera and screen recordings",
    "largest oldest videos",
    "before 2024-02-31",
    "free 500MB except today",
    "keep my latest 12 videos",
    "duplicates before 2023",
    "do something else",
    "free 1GB from photos",
    "1/2gb",
    "shrink my 3.5 videos",
  ]) {
    const g = parseGoal(text);
    assert(g.action === "help" && g.error, text + " " + JSON.stringify(g));
  }
});

const now = Date.now();
const day = 86400000;
function video(id, mb, seconds, props = {}) {
  return {
    id,
    size: mb * 1e6,
    name: "VID_20231212_145633_" + id + ".mp4",
    width: 1920,
    height: 1080,
    duration: seconds,
    locked: false,
    modified: now - 90 * day,
    taken: now - 90 * day,
    added: now - 90 * day,
    ...props,
  };
}
const videos = [
  video("pinned", 2000, 2, { locked: true }),
  video("quick", 45, 5),
  video("screen", 65, 14, { name: "Screen_Recording_20260101_000000.mp4" }),
  video("old", 26, 9, {
    taken: now - 365 * day,
    modified: now - 365 * day,
    added: now - 365 * day,
  }),
  video("long", 450, 1300),
  video("low", 1, 100),
  video("new", 30, 6, {
    taken: now - day,
    added: now - day,
    modified: now - day,
  }),
];
const pick = (text, free = 10e9, items = videos) =>
  chooseVideos(items, parseGoal(text), free).map((v) => v.id);
test("recommendations honor locks, time, available bytes and source filters", () => {
  const before = JSON.stringify(videos);
  assert.deepEqual(pick("free 5MB"), ["quick"]);
  assert.deepEqual(pick("only screen recordings"), ["screen"]);
  assert.deepEqual(pick("oldest camera video"), ["old"]);
  assert.deepEqual(pick("3 largest videos"), ["long", "screen", "quick"]);
  assert.deepEqual(pick("shrink 2 smallest clips"), ["old", "new"]);
  assert(!pick("keep last 30 days").includes("new"));
  assert(!pick("free 5GB").includes("low"));
  assert.deepEqual(pick("free 1GB", 150e6), []);
  assert.deepEqual(pick("free 1GB", 165e6), []);
  assert.deepEqual(pick("free 1GB but keep family videos"), []);
  assert.deepEqual(pick("find duplicates"), []);
  assert.equal(JSON.stringify(videos), before);
});
test("explicit constraints stay strict when nothing qualifies", () => {
  const examples = [
    video("small", 20, 5, { name: "ScreenRecording_A.mp4" }),
    video("locked", 60, 5, { locked: true }),
    video("invalid", 9, 5, { width: 0 }),
    video("bad-time", 9, 5, { duration: NaN }),
  ];
  assert.deepEqual(pick("camera clips only", 10e9, examples), []);
  assert.deepEqual(pick("only screen recordings", 10e9, examples), ["small"]);
  assert.deepEqual(pick("only videos before 2001", 10e9, examples), []);
  assert.deepEqual(
    chooseVideos(examples, { action: "space", target: 0 }, 1e9),
    [],
  );
  assert.deepEqual(
    chooseVideos(examples, { action: "space", limit: 4.5 }, 1e9),
    [],
  );
});

test("big goals reach for larger clips within a single batch", () => {
  const many = Array.from({ length: 20 }, (_, i) => video(String(i), 12, 2));
  const large = video("large", 490, 180);
  assert(pick("free 200mb", 5e9, [...many, large]).includes("large"));
  const result = pick("free 1GB", 5e9, many);
  assert.equal(result.length, 20);
  assert.equal(new Set(result).size, 20);
  assert.equal(pick("free 1GB", 190e6, many).length <= 3, true);
});

test("if measured savings fall short, the native queue has eligible backups", () => {
  const pool = Array.from({ length: 12 }, (_, i) =>
    video(String(i), 26, 5, { locked: i === 7 }),
  );
  const goal = parseGoal("free 12 MB");
  const first = chooseVideos(pool, goal, 10e9);
  const queued = chooseVideos(pool, goal, 10e9, true);
  assert.equal(first.length, 1);
  assert.equal(queued.length, 11);
  assert.deepEqual(queued.slice(0, 1), first);
  assert(queued.every((v) => !v.locked));
  assert.equal(chooseVideos(pool, { ...goal, limit: 2 }, 10e9, true).length, 2);
  assert.equal(
    chooseVideos(pool, { ...goal, filter: "screen" }, 10e9, true).length,
    0,
  );
  assert.equal(chooseVideos(pool, goal, 190e6, true).length, 1);
});

test("everyday phrasing works and long footage is a last resort", () => {
  for (const text of ["clear 1 GB", "give me 1 gig", "my phone is full", "I'd like to free up 1 GB"])
    assert.equal(parseGoal(text).target, 1e9, text);
  assert.equal(parseGoal("videos older than 6 months").preserveDays, 180);
  assert.equal(parseGoal("find repeats").action, "repeats");
  assert.equal(parseGoal("back up my 3 largest videos").action, "help");
  const clips = [0, 1, 2, 3].map((i) => video("five" + i, 640, 300));
  assert.notEqual(pick("free 1 GB", 30e9, [video("twohour", 9000, 7200), ...clips])[0], "twohour");
  assert(!pick("free 200 MB", 30e9, [video("copy", 640, 300, { made: true }), ...clips]).includes("copy"));
});
