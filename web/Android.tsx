import {
  useEffect,
  useRef,
  useState,
  type ComponentType,
  type ReactNode,
} from "react";
import {
  ArrowLeft,
  Bell,
  Check,
  CircleCheck,
  Film,
  HardDrive,
  Layers,
  LockKeyhole,
  Play,
  RefreshCw,
  Search,
  Trash2,
  X,
  AlertCircle,
  FolderCheck,
  ChevronRight,
  CirclePlay,
  Copy,
  Clock,
} from "lucide-react";
import {
  initial,
  fmt,
  count,
  time,
  toggle,
  sum,
  title,
  type Config,
  type Job,
  type Video,
  type Plan,
} from "./lib";
import { native, type Work } from "./device";
import Player from "./Player";
import Storage from "./Storage";
import LastCopy from "./LastCopy";
import "./android.css";
import { Result, Working } from "./Guide";
import Home from "./Home";
import { parseGoal, chooseVideos } from "./intent";

type Clip = Video & {
  locked: boolean;
  made?: boolean;
  taken: number;
  modified: number;
  added: number;
};
type Library = {
  items: Clip[];
  protectedCount: number;
  total: number;
  free: number;
  capacity: number;
};
type Receipt = {
  receipt: string;
  written: number;
  originals: string[];
  bytes: number;
};
type Family = {
  keep: string;
  others: string[];
  shared: number;
  alone: number;
  bytes: number;
};
type Panel = "repeats" | "done" | "home" | "result" | "library" | "plan" | "last" | "duplicates";
type DialogProps = { title: string; close: () => void; children: ReactNode };
const source = { id: "device" } as Job;

function VideoRow({
  clip,
  checked,
  toggle,
  preview,
  keeper = false,
  open = false,
}: {
  open?: boolean;
  clip: Clip;
  checked: boolean;
  keeper?: boolean;
  toggle: () => void;
  preview: () => void;
}) {
  const date = new Date(clip.taken || clip.modified || clip.added);
  return (
    <div
      className={"device-row " + (checked ? "checked" : "")}
      data-clip={clip.id}
    >
      <button
        aria-label={"Play " + clip.name}
        className="device-img"
        onClick={preview}
      >
        <img
          alt=""
          loading="lazy"
          src={"/api/jobs/device/media/" + clip.thumb}
        />
        <Play size={12} fill="currentColor" />
        <small>{time(clip.duration)}</small>
      </button>
      <button
        className="device-label"
        onClick={(clip.locked && !open) || keeper ? preview : toggle}
        aria-pressed={checked}
      >
        <div>
          <b>{title(clip)}</b>
          <span>
            {fmt(clip.size)} ·{" "}
            {date.toLocaleDateString(undefined, {
              month: "short",
              day: "numeric",
              year: "numeric",
            })}
          </span>
        </div>
        {keeper ? (
          <em>Keep</em>
        ) : clip.locked && !open ? (
          <LockKeyhole aria-label="Protected" />
        ) : (
          <i>{checked && <Check size={14} />}</i>
        )}
      </button>
    </div>
  );
}

export default function Android({
  Dialog,
}: {
  Dialog: ComponentType<DialogProps>;
}) {
  const [lib, setLib] = useState<Library>(),
    [access, setAccess] = useState(true),
    [tab, setTab] = useState<Panel>("home");
  const [picks, setPicks] = useState<string[]>([]),
    [dups, setDups] = useState<string[][]>([]),
    [trash, setTrash] = useState<string[]>([]);
  const [alerts, setAlerts] = useState<boolean>();
  const [declined, setDeclined] = useState(false);
  const [lastMode, setLastMode] = useState(false);
  const [sort, setSort] = useState("Largest"),
    [search, setSearch] = useState(""),
    [limit, setLimit] = useState(30);
  const [job, setJob] = useState<Job>(),
    [config, setConfig] = useState<Config>(),
    [draft, setDraft] = useState<Config>(),
    [plan, setPlan] = useState<Plan>(),
    [skipped, setSkipped] = useState(0);
  const [busy, setBusy] = useState(""),
    [meter, setMeter] = useState(0),
    [error, setError] = useState(""),
    [note, setNote] = useState("");
  const [preview, setPreview] = useState<Clip>(),
    [dialog, setDialog] = useState<"save" | "confirm">(),
    [receipt, setReceipt] = useState<Receipt>();
  const [families, setFamilies] = useState<Family[]>([]),
    [family, setFamily] = useState<Family>();
  const [waiting, setWaiting] = useState<Receipt>(),
    [gone, setGone] = useState({ bytes: 0, count: 0, final: false }),
    [work, setWork] = useState<Work>(),
    [leaving, setLeaving] = useState(false),
    [unlocking, setUnlocking] = useState<{
      id: string;
      done: (ok: boolean) => void;
    }>();
  const started = useRef(0);
  const sequence = useRef(0);
  const items = lib?.items ?? [];
  const clips = new Map(items.map((c) => [c.id, c]));
  const chosen = items.filter((v) => picks.includes(v.id));
  const selected = items.filter((v) => trash.includes(v.id));
  const filtered = items
    .filter(
      (c) =>
        (sort !== "Protected" || c.locked) &&
        (sort !== "Selected" || picks.includes(c.id)) &&
        c.name.toLowerCase().includes(search.toLowerCase()),
    )
    .sort((a, b) =>
      sort === "Largest"
        ? b.size - a.size
        : (b.taken || b.added) - (a.taken || a.added),
    );
  function move(dest: Panel) {
    setTab(dest);
    setDialog(undefined);
    setError("");
    setNote("");
    window.scrollTo(0, 0);
  }
  function begin(msg: string) {
    setBusy(msg);
    setMeter(0);
    setWork(undefined);
    started.current = Date.now();
    setNote("");
    setError("");
  }
  function problem(e: unknown) {
    const msg = (e as Error).message;
    if (msg !== "Canceled") setError(msg);
    else setNote("Canceled. Your originals are unchanged.");
  }
  async function load(ask = false, message = "") {
    begin("Reading video library");
    try {
      const allowed = await native<boolean>(ask ? "permission" : "access");
      setAccess(allowed);
      if (!allowed) {
        setLib(undefined);
        return;
      }
      const data = await native<Library>("scan");
      setLib(data);
      const open = await native<Receipt>("pending");
      setWaiting(open.receipt ? open : undefined);
      setPicks([]);
      setTrash([]);
      setJob(undefined);
      setConfig(undefined);
      setDraft(undefined);
      setReceipt(undefined);
      setLimit(30);
      setSearch("");
      if (tab === "library") {
        setSort(sort === "Selected" ? "Largest" : sort);
        move("library");
      } else {
        setSort("Largest");
        setLastMode(false);
        move("home");
      }
      setNote(message);
    } catch (e) {
      problem(e);
    } finally {
      setBusy("");
    }
  }
  useEffect(() => {
    window.roomWork = setWork;
    window.roomStatus = (msg, pct) => {
      if (msg === "Checking picture and sound") {
        window.roomComparison?.(pct);
        return;
      }
      setBusy(msg);
      setMeter(pct);
    };
    void native<boolean>("alerts")
      .then(setAlerts)
      .catch(() => {});
    void load();
    return () => {
      window.roomStatus = undefined;
      window.roomWork = undefined;
    };
  }, []);
  function back() {
    if (busy) return false;
    if (leaving) {
      setLeaving(false);
      return true;
    }
    if (unlocking) {
      void confirmUnlock(false);
      return true;
    }
    if (preview || dialog) {
      setDialog(undefined);
      setPreview(undefined);
      return true;
    }
    if (tab === "last" && family) {
      void native("clear").catch(problem);
      setJob(undefined);
      setFamily(undefined);
      setLastMode(false);
      move("repeats");
      return true;
    }
    if (tab === "result" && !receipt && !job?.demo && (plan?.saved ?? 0) > 0) {
      setLeaving(true);
      return true;
    }
    if (tab === "last" && !lastMode) {
      move("plan");
      return true;
    }
    if (tab === "plan") {
      sequence.current++;
      setDraft(undefined);
      move("result");
      return true;
    }
    return leave();
  }
  function leave() {
    setLeaving(false);
    setFamily(undefined);
    if (tab !== "home") {
      if (receipt || tab === "done") {
        void load();
        return true;
      }
      void native("clear").catch(problem);
      setJob(undefined);
      setPlan(undefined);
      setDraft(undefined);
      setTrash([]);
      sequence.current++;
      setPicks([]);
      setLastMode(false);
      move("home");
      return true;
    }
    return false;
  }
  useEffect(() => {
    window.roomBack = back;
    return () => {
      window.roomBack = undefined;
    };
  });
  function browse(last = false, order = "Largest") {
    setLastMode(last);
    setPicks([]);
    setSearch("");
    setSort(order);
    setLimit(30);
    move("library");
  }
  async function ask(text: string) {
    if (busy || !lib) return;
    const goal = parseGoal(text);
    setNote("");
    setError("");
    if (goal.action === "help") {
      setNote(
        goal.error ??
          "Try “Free 1 GB”, “Shrink my 3 largest videos” or “Screen recordings older than 30 days”.",
      );
      return;
    }
    if (goal.action === "browse") return browse();
    if (goal.action === "protected") return browse(false, "Protected");
    if (goal.action === "last") return browse(true);
    if (goal.action === "repeats") return findRepeats();
    if (goal.action === "duplicates") return scanCopies();
    begin("Choosing videos");
    try {
      const fresh = await native<Library>("scan");
      setLib(fresh);
      const candidates = chooseVideos(fresh.items, goal, fresh.free, true);
      if (!candidates.length) {
        setNote(
          fresh.free <= 150e6
            ? "There’s too little working space. Try finding duplicates."
            : "I couldn’t find a matching unlocked video with room for a smaller copy. Try another request or select videos.",
        );
        setBusy("");
        return;
      }
      await prepare(
        true,
        candidates.map((v) => v.id),
        goal.target,
      );
    } catch (e) {
      problem(e);
      setBusy("");
    }
  }
  async function sample() {
    begin("Opening the sample");
    try {
      const job = await native<Job>("sample");
      const c = initial(job);
      setPlan(await native<Plan>("plan", c));
      setJob(job);
      setConfig(c);
      setReceipt(undefined);
      setLastMode(true);
      setSkipped(0);
      move("last");
    } catch (e) {
      problem(e);
    } finally {
      setBusy("");
    }
  }
  async function findRepeats() {
    begin("Looking for repeats");
    try {
      setLib(await native<Library>("scan"));
      const found = await native<Family[]>("repeats");
      setFamilies(
        // Lead with the ones where deleting would cost something.
        found.sort(
          (a, b) =>
            Number(b.alone >= 0.5) - Number(a.alone >= 0.5) ||
            b.bytes - a.bytes,
        ),
      );
      setLastMode(false);
      move("repeats");
    } catch (e) {
      problem(e);
    } finally {
      setBusy("");
    }
  }
  async function openFamily(f: Family) {
    // The first ID is the one Last Copy starts with, so lead with the ones that can go.
    const free = f.others.filter((id) => !clips.get(id)?.locked);
    setLastMode(true);
    // Protected ones can be checked too. Saving and Trash still refuse them.
    setFamily({ ...f, others: free.length ? free : f.others });
    await prepare(false, [...f.others, f.keep]);
  }
  async function prepare(encode: boolean, ids = picks, target?: number) {
    begin(encode ? "Preparing video comparisons" : "Opening Last Copy");
    try {
      const job = await native<Job>("prepare", {
        ids,
        encode,
        stopAt: target ?? 0,
      });
      const c = initial(job);
      if (encode)
        c.target =
          target ??
          job.items.reduce(
            (s, v) => s + v.size - Math.min(...v.options.map((o) => o.size)),
            0,
          );
      const p = await native<Plan>("plan", c);
      setJob(job);
      setConfig(c);
      setPlan(p);
      setSkipped(0);
      setDraft(undefined);
      setReceipt(undefined);
      move(encode ? "result" : "last");
    } catch (e) {
      problem(e);
    } finally {
      setBusy("");
    }
  }
  async function update(c: Config, skip = skipped, apply = false) {
    const token = ++sequence.current;
    if (apply) begin("Checking rescued moments");
    setDraft(c);
    try {
      if (!apply) await new Promise((r) => setTimeout(r, 90));
      if (token !== sequence.current) return;
      const p = await native<Plan>("plan", c);
      if (token !== sequence.current) return;
      setConfig(c);
      setPlan(p);
      setSkipped(skip);
      if (apply) {
        setLastMode(false);
        setFamily(undefined);
        move(skip ? "plan" : "result");
      }
    } catch (e) {
      if (apply) throw e;
      problem(e);
    } finally {
      if (token === sequence.current) {
        setDraft(undefined);
        setBusy("");
      }
    }
  }
  async function scanCopies() {
    begin("Checking for identical videos");
    try {
      const refreshed = await native<Library>("scan");
      setLib(refreshed);
      const byId = new Map(refreshed.items.map((v) => [v.id, v]));
      const groups = await native<string[][]>("duplicates");
      if (groups.some((g) => g.some((id) => !byId.has(id)))) {
        await load(false, "Library changed. Check copies again.");
        return;
      }
      setDups(groups);
      setTrash(
        groups.flatMap((g) => g.slice(1)).filter((id) => !byId.get(id)?.locked),
      );
      move("duplicates");
    } catch (e) {
      problem(e);
    } finally {
      setBusy("");
    }
  }
  async function save() {
    setDialog(undefined);
    begin("Saving smaller copies");
    try {
      const result = await native<Receipt>("save", config);
      setReceipt(result);
      setTrash(result.originals);
      setDialog("save");
    } catch (e) {
      setDialog(undefined);
      problem(e);
    } finally {
      setBusy("");
    }
  }
  async function requestTrash() {
    setDialog(undefined);
    begin("Verifying originals");
    try {
      const ok = await native<boolean>("trash", {
        ids: trash,
        duplicates: tab === "duplicates",
        receipt: receipt?.receipt,
      });
      if (ok) {
        setGone({ bytes: sum(selected), count: trash.length, final: false });
        setWaiting(undefined);
        setReceipt(undefined);
        move("done");
      } else {
        setDialog(undefined);
        setNote("Nothing moved to Trash.");
      }
    } catch (e) {
      setDialog(undefined);
      problem(e);
    } finally {
      setBusy("");
    }
  }
  async function freeNow() {
    begin("Waiting for Android");
    try {
      if (await native<boolean>("purge")) {
        setGone({ ...gone, final: true });
        setLib(await native<Library>("scan"));
      }
    } catch (e) {
      problem(e);
    } finally {
      setBusy("");
    }
  }
  function finishCleanup() {
    if (!waiting) return;
    setReceipt(waiting);
    setTrash(waiting.originals);
    setDialog("confirm");
  }
  // Fraction of the goal, counting the part of the current video that is done.
  const goalMeter =
    work && work.goal > 0
      ? Math.min(
          99,
          (100 * (work.found + (Math.min(work.guess, work.goal) * meter) / 100)) /
            work.goal,
        )
      : meter;
  const elapsed = (Date.now() - started.current) / 1000;
  const remaining = (elapsed * (100 - goalMeter)) / Math.max(1, goalMeter);
  const eta =
    busy && goalMeter > 4 && elapsed > 5
      ? remaining < 50
        ? "less than a minute left"
        : "about " + Math.round(remaining / 60 + 0.2) + " min left"
      : "";
  // Home is the quiet moment to read new videos' sound for the next Find repeats.
  const resting = tab === "home" && !busy && !!lib && access;
  useEffect(() => {
    if (resting) native("idle").catch(() => {});
  }, [resting]);
  // One at a time, by hand. Resolves true once Android's list agrees.
  const unlock = (id: string) =>
    new Promise<boolean>((done) => setUnlocking({ id, done }));
  async function confirmUnlock(yes: boolean) {
    const ask = unlocking;
    setUnlocking(undefined);
    if (!ask) return;
    if (yes)
      try {
        await native("unlock", { id: ask.id });
        return ask.done(true);
      } catch (e) {
        problem(e);
      }
    ask.done(false);
  }
  const choose = (v: Clip) => {
    if (v.locked && !lastMode) return;
    if (picks.length >= (lastMode ? 8 : 20) && !picks.includes(v.id)) {
      setError("Choose up to " + (lastMode ? 8 : 20) + " videos at a time.");
      return;
    }
    setPicks(toggle(picks, v.id));
    setError("");
  };
  const dupExtras = dups
    .flatMap((g) => g.slice(1))
    .filter((id) => !clips.get(id)?.locked);
  const small = plan?.entries.filter((e) => e.type !== "original") ?? [];
  const notice = (error || note) && (
    <div
      className={"phone-notice " + (error ? "warning" : "success")}
      role="status"
    >
      {error ? <AlertCircle /> : <CircleCheck />}
      <span>{error || note}</span>
      <button
        onClick={() => {
          setError("");
          setNote("");
        }}
      >
        <X />
      </button>
    </div>
  );
  const duplicateTab = tab === "duplicates";
  return (
    <div
      className={
        "device-app " +
        (tab === "home" ? "guide-page" : tab === "result" ? "result-page" : "")
      }
    >
      {tab !== "home" && (
          <div className="device-top">
            <button onClick={back} disabled={!!busy} className="link">
              <ArrowLeft />{" "}
              {tab === "last" && family
                ? "Repeats"
                : tab === "last" && !lastMode
                ? "Storage plan"
                : tab === "plan"
                  ? "Summary"
                  : "Home"}
            </button>
            {tab === "library" ? (
              <button
                className="icon"
                onClick={() => load()}
                aria-label="Refresh library"
              >
                <RefreshCw />
              </button>
            ) : tab === "plan" &&
              !receipt &&
              job &&
              job.items.length > 1 &&
              job.items.length <= 8 ? (
              <button
                className="link"
                disabled={!!draft}
                onClick={() => move("last")}
              >
                <Layers />
                Last Copy
              </button>
            ) : (
              <span>Make Room</span>
            )}
          </div>
      )}
      <main className="wrap" inert={!!busy && !!lib}>
        {(tab !== "home" || !lib || !access) && notice}
        {!access && !job ? (
          <section className="welcome">
            <img src="/mark.svg" alt="" />
            <h1>Free up space without losing a moment.</h1>
            <p>
              Make Room shrinks videos and finds repeats, all on this phone. It
              has no internet access, so your videos can’t leave it.
            </p>
            <button className="primary wide" onClick={() => load(true)}>
              <Film />
              Allow all videos
            </button>
            <button className="secondary wide" onClick={sample}>
              <CirclePlay />
              See an example first
            </button>
            <p>Nothing is deleted unless you confirm it twice.</p>
          </section>
        ) : !lib && !job ? (
          <section className="empty">
            <HardDrive />
            <p>Reading your library</p>
            {error && (
              <button className="secondary" onClick={() => load()}>
                Try again
              </button>
            )}
          </section>
        ) : tab === "home" ? (
          <Home
            free={lib!.free}
            capacity={lib!.capacity}
            total={lib!.total}
            videos={items.length}
            ask={ask}
            notice={notice}
            waiting={waiting}
            finish={finishCleanup}
            repeats={findRepeats}
            rows={[
              {
                icon: <Copy />,
                name: "Exact duplicates",
                go: () => ask("Find duplicates"),
              },
              {
                icon: <Film />,
                name: "Choose videos",
                go: () => browse(),
              },
              {
                icon: <CirclePlay />,
                name: "See an example",
                go: sample,
              },
            ]}
            locked={() => browse(false, "Protected")}
          />
        ) : tab === "library" ? (
          <>
            <div className="phone-list-title">
              <h2>{lastMode ? "Last Copy" : "Select videos"}</h2>
              <div>
                <Search />
                <input
                  aria-label="Find a video"
                  placeholder="Search"
                  value={search}
                  onChange={(e) => {
                    setSearch(e.target.value);
                    setLimit(30);
                  }}
                />
              </div>
            </div>
            <div className="filters">
              {["Largest", "Recent", "Protected", "Selected"].map((key) => (
                <button
                  key={key}
                  className={key === sort ? "active" : ""}
                  onClick={() => {
                    setSort(key);
                    setLimit(30);
                  }}
                >
                  {key}
                  {key === "Selected" && picks.length ? " " + picks.length : ""}
                </button>
              ))}
            </div>
            <p className="guide">
              {sort === "Protected"
                ? lib!.protectedCount +
                  " locked. Your 10 newest by each date, previously protected videos and favorites stay safe."
                : lastMode
                  ? "Pick the video you might delete, then up to 7 others. You’ll see what only the first one has."
                  : "Pick videos to shrink. Each smaller copy is checked against the original."}
            </p>
            <div className="device-list">
              {filtered.slice(0, limit).map((c) => (
                <VideoRow
                  key={c.id}
                  clip={c}
                  open={lastMode}
                  checked={picks.includes(c.id)}
                  toggle={() => choose(c)}
                  preview={() => setPreview(c)}
                />
              ))}
            </div>
            {filtered.length === 0 && (
              <p className="empty">No videos here yet.</p>
            )}
            {limit < filtered.length && (
              <button
                className="secondary wide"
                onClick={() => setLimit(limit + 40)}
              >
                Show more
              </button>
            )}
            {picks.length > 0 && (
              <div className="batch-bar">
                <div className="flexline">
                  <strong>
                    {picks.length} selected · {fmt(sum(chosen))}
                  </strong>
                  <button className="link" onClick={() => setPicks([])}>
                    Clear
                  </button>
                </div>
                <button
                  className="primary wide build"
                  onClick={() => prepare(!lastMode)}
                  disabled={lastMode && picks.length < 2}
                >
                  {lastMode
                    ? picks.length < 2
                      ? "Select one more video"
                      : "Compare"
                    : "Shrink " + count(picks.length, "video")}
                </button>
              </div>
            )}
          </>
        ) : tab === "repeats" ? (
          <>
            <div className="pagehead">
              <div>
                <h1>
                  {families.length
                    ? count(families.length, "repeated moment")
                    : "No repeats found"}
                </h1>
                <p>
                  {families.length
                    ? "Tap one to see what each video has that the others don’t."
                    : "No two videos share the same sound and picture in their first minute. Silent videos aren’t included."}
                </p>
              </div>
            </div>
            {families.map((f) => (
              <button
                key={f.keep}
                className="repeat"
                onClick={() => openFamily(f)}
              >
                <div className="repeat-art">
                  {[f.keep, ...f.others].slice(0, 4).map((id) => (
                    <img
                      key={id}
                      alt=""
                      loading="lazy"
                      src={"/api/jobs/device/media/" + id + "-thumb"}
                    />
                  ))}
                </div>
                <b>
                  {f.others.length + 1} videos, one moment
                  {f.bytes > 0 ? " · " + fmt(f.bytes) : ""}
                </b>
                <p>
                  {f.alone >= 0.5 ? (
                    <em>
                      {Number(f.alone.toFixed(1))} s would be lost by keeping
                      only the best one
                    </em>
                  ) : (
                    "The best one has everything"
                  )}
                </p>
              </button>
            ))}
            <button className="secondary wide" onClick={() => browse(true)}>
              <Layers /> Compare videos I choose
            </button>
          </>
        ) : tab === "done" ? (
          <section className="plan-answer">
            <div className="answer-art">
              <CircleCheck />
            </div>
            <p className="answer-label">
              {gone.final ? "Deleted for good" : "In Trash for 30 days"}
            </p>
            <h1>{fmt(gone.bytes)}</h1>
            <p className="answer-detail">
              {gone.final
                ? fmt(lib!.free) + " free on this phone now."
                : count(gone.count, "original") +
                  " moved to Trash. Android only gives the space back when they leave Trash."}
            </p>
            <div className="answer-buttons">
              {!gone.final && (
                <button className="secondary wide" onClick={freeNow}>
                  <Trash2 /> Delete them forever now
                </button>
              )}
              <button className="primary wide" onClick={() => load()}>
                Done
              </button>
            </div>
          </section>
        ) : duplicateTab ? (
          <>
            <div className="pagehead">
              <div>
                <h1>Exact duplicates</h1>
                <p>
                  {count(dups.length, "group")} · Up to{" "}
                  {fmt(dupExtras.reduce((s, id) => s + clips.get(id)!.size, 0))}{" "}
                  recoverable
                </p>
              </div>
            </div>
            {dups.length === 0 ? (
              <div className="panel empty">
                <CircleCheck />
                <h2>No identical files found</h2>
                <p>
                  To compare different edits, select videos in your library and
                  open Last Copy.
                </p>
              </div>
            ) : (
              <>
                <p>
                  These files are identical. One of each always stays.
                </p>
                {dups.map((g, i) => (
                  <div key={i} className="duplicates panel">
                    {g.map((id, j) => (
                      <VideoRow
                        key={id}
                        clip={clips.get(id)!}
                        checked={trash.includes(id)}
                        toggle={() => setTrash(toggle(trash, id))}
                        preview={() => setPreview(clips.get(id))}
                        keeper={j === 0}
                      />
                    ))}
                  </div>
                ))}
                {!!trash.length && (
                  <div className="batch-bar">
                    <button
                      className="primary wide"
                      onClick={() => setDialog("confirm")}
                    >
                      <Trash2 />
                      Review{" "}
                      {trash.length +
                        (trash.length === 1 ? " copy" : " copies")}{" "}
                      · {fmt(sum(selected))}
                    </button>
                  </div>
                )}
              </>
            )}
          </>
        ) : job && config && plan ? (
          tab === "result" ? (
            <Result
              device
              saved={!!receipt}
              job={job}
              plan={plan}
              demo={job.demo}
              onInspect={() => move("plan")}
              primary={() =>
                receipt
                  ? setDialog("confirm")
                  : skipped
                    ? move("plan")
                    : void save()
              }
              other={() => {
                if (receipt) void load();
                else back();
              }}
              needsReview={!!skipped}
            />
          ) : tab === "last" ? (
            <LastCopy
              key={job.items.map((v) => v.id).join()}
              start={family?.others}
              unlock={job.demo ? undefined : unlock}
              checkFirst={lastMode}
              job={job}
              config={config}
              onBack={back}
              apply={(c, s) => update(c, s, true)}
            />
          ) : (
            <>
              {receipt && (
                <button
                  className="success wide"
                  onClick={() => setDialog("save")}
                >
                  <FolderCheck />
                  View saved plan and cleanup options
                </button>
              )}
              <Storage
                job={job}
                plan={plan}
                config={draft ?? config}
                update={(c) => {
                  if (!receipt) void update(c);
                  else setDialog("save");
                }}
                reset={() =>
                  receipt ? setDialog("save") : update(initial(job), 0)
                }
                busy={!!draft}
                onLast={() => (receipt ? setDialog("save") : move("last"))}
                onExport={() => setDialog("save")}
                skipped={skipped}
              />
            </>
          )
        ) : null}
      </main>
      {preview && (
        <Dialog title={title(preview)} close={() => setPreview(undefined)}>
          <Player job={source} video={{ ...preview, audio: true }} auto sound />
          <p>
            {fmt(preview.size)} · {preview.width} × {preview.height}
          </p>
        </Dialog>
      )}
      {dialog === "save" && plan && (
        <Dialog
          title={receipt ? "Saved" : "Save to phone"}
          close={() => setDialog(undefined)}
        >
          {receipt ? (
            <>
              <div className="success">
                <FolderCheck />{" "}
                {receipt.written
                  ? count(receipt.written, "new video") +
                    " verified in Movies/Make Room."
                  : "Your retained copies cover this selection."}
              </div>
              <p>
                The originals are still in your library. Watch the
                new copies in your gallery first. If they look right,
                remove the originals to get the space back.
              </p>
              <button
                className="primary wide"
                onClick={() => setDialog("confirm")}
              >
                <Trash2 /> Remove {count(trash.length, "original")}
              </button>
              <button className="secondary wide" onClick={() => load()}>
                Keep both for now
              </button>
            </>
          ) : (
            <>
              <p>
                Keep existing originals that fit the plan. Write new copies to
                Movies/Make Room and verify their contents.
              </p>
              <div className="filelist">
                {small.map((e) => (
                  <div key={e.key}>
                    <b>{e.name}</b>
                    <small>
                      {e.type === "rescue" ? "Rescued" : "Smaller copy"} ·{" "}
                      {fmt(e.size)}
                    </small>
                  </div>
                ))}
              </div>
              {skipped > 0 ? (
                <p className="warning">
                  Rescue all unmatched moments in Last Copy before saving.
                </p>
              ) : plan.saved <= 0 ? (
                <p>Adjust the target or select a larger video to save space.</p>
              ) : (
                <p>
                  <b>{fmt(plan.saved)} recoverable</b> after the replaced
                  originals leave Trash.
                </p>
              )}
              <button
                className="primary wide"
                disabled={!!skipped || plan.saved <= 0}
                onClick={save}
              >
                Save to my gallery
              </button>
            </>
          )}
        </Dialog>
      )}
      {dialog === "confirm" && (
        <Dialog
          title={"Move " + count(selected.length, "video") + " to Trash?"}
          close={() => setDialog(undefined)}
        >
          <p>
            Android will ask you once more. You can restore them from Trash for
            30 days.
          </p>
          <div className="filelist">
            {selected.map((c) => (
              <div key={c.id}>
                <b>{c.name}</b>
                <small>{fmt(c.size)}</small>
              </div>
            ))}
          </div>
          <button
            className="secondary wide"
            onClick={() => setDialog(undefined)}
          >
            Cancel
          </button>
          <button
            className="primary wide"
            disabled={!selected.length}
            onClick={requestTrash}
          >
            <Trash2 /> Move to Trash · {fmt(sum(selected))}
          </button>
        </Dialog>
      )}
      {unlocking && (
        <Dialog title="Unlock this video?" close={() => confirmUnlock(false)}>
          <p>
            “{title(clips.get(unlocking.id)!)}” is one of your 10 newest videos.
            Unlocking lets you move it to Trash. The others stay protected.
          </p>
          <button className="primary wide" onClick={() => confirmUnlock(false)}>
            Keep it protected
          </button>
          <button
            className="secondary wide"
            onClick={() => confirmUnlock(true)}
          >
            Unlock this one
          </button>
        </Dialog>
      )}
      {leaving && (
        <Dialog title="Leave without saving?" close={() => setLeaving(false)}>
          <p>
            The smaller copies aren’t in your gallery yet. If you leave, they
            are thrown away. Your originals stay as they are.
          </p>
          <button className="primary wide" onClick={() => setLeaving(false)}>
            Stay
          </button>
          <button className="secondary wide" onClick={() => leave()}>
            Throw them away
          </button>
        </Dialog>
      )}
      {busy && lib && (
        <Working
          stage={busy}
          meter={goalMeter}
          overall
          left={eta}
          picture={
            work ? "/api/jobs/device/media/" + work.id + "-thumb" : undefined
          }
          cancel={() => window.Room!.stop()}
          caption={
            alerts
              ? "You can switch apps. I’ll notify you when it’s ready."
              : "You can switch apps. Come back here to review the result."
          }
          extra={
            work && work.goal > 0 && work.found > 0 ? (
              <button
                className="link notify"
                onClick={() => window.Room?.finish?.()}
              >
                <Check size={16} />
                Stop here and use {fmt(work.found)}
              </button>
            ) : busy.startsWith("Looking for repeats") && meter > 8 ? (
              <button
                className="link notify"
                onClick={() => window.Room?.finish?.()}
              >
                <Check size={16} />
                Show what’s found so far
              </button>
            ) : alerts === false && !declined ? (
              <button
                className="link notify"
                onClick={async () => {
                  const allowed = await native<boolean>("allowAlerts").catch(
                    () => false,
                  );
                  setAlerts(allowed);
                  setDeclined(!allowed);
                }}
              >
                <Bell size={16} />
                Notify me when ready
              </button>
            ) : null
          }
        />
      )}
    </div>
  );
}
