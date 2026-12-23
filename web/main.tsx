import { useState, useRef, useEffect, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import {
  HardDrive,
  X,
  Layers,
  Plus,
  SlidersHorizontal,
  FileVideo,
  Upload,
  CircleAlert,
  LoaderCircle,
  LaptopMinimal,
} from "lucide-react";
import "@fontsource-variable/inter";
import "@fontsource-variable/manrope";
import "./style.css";
import {
  type Job,
  type Plan,
  type Config,
  type Review,
  base,
  initial,
  request,
  upload,
  fmt,
} from "./lib";
import Storage from "./Storage";
import LastCopy from "./LastCopy";
import Export from "./Export";
import Android from "./Android";
import { onPhone } from "./device";
import { Guide, GuideHeader, Result, Working } from "./Guide";
import { parseGoal } from "./intent";
import { sum } from "./lib";
import "./guide.css";

function Dialog({
  title,
  children,
  close,
}: {
  title: string;
  children: ReactNode;
  close: () => void;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    ref.current!.showModal();
  }, []);
  return (
    <dialog
      ref={ref}
      aria-label={title}
      onCancel={close}
      onClick={(e) => {
        if (e.target === e.currentTarget) close();
      }}
    >
      <div className="dialog-body">
        <div className="flexline">
          <h2>{title}</h2>
          <button className="icon" onClick={close} aria-label="Close dialog">
            <X />
          </button>
        </div>
        {children}
      </div>
    </dialog>
  );
}
type Current = { job: Job; config: Config; plan: Plan; skipped: number };
type Progress = {
  title: string;
  message: string;
  percent: number;
  step: number;
};
const remember = "make-room.session.v1";
const closeJob = (j?: Job) => {
  if (j && !j.demo) void request(base(j), undefined, "DELETE").catch(() => {});
};
function App() {
  const [current, setCurrent] = useState<Current>(),
    [draft, setDraft] = useState<Config>(),
    [last, setLast] = useState(false);
  const [progress, setProgress] = useState<Progress>(),
    [error, setError] = useState(""),
    [modal, setModal] = useState<"import" | "export">();
  const [screen, setScreen] = useState<"home" | "plan" | "result">("home");
  const [activeDrop, setDrop] = useState(false);
  const generation = useRef(0),
    active = useRef<AbortController | null>(null),
    input = useRef<HTMLInputElement>(null);
  const config = draft ?? current?.config;
  const { job, plan, skipped } = current ?? {};
  function page(dest: boolean) {
    setLast(dest);
    setScreen("plan");
    setModal(undefined);
    setError("");
    window.scrollTo(0, 0);
  }
  useEffect(() => {
    void openLibrary();
  }, []);
  useEffect(() => {
    if (current)
      sessionStorage.setItem(
        remember,
        JSON.stringify({ id: current.job.id, config: current.config }),
      );
  }, [current]);
  async function openLibrary(
    mode: "restore" | "demo" | "files" = "restore",
    files: File[] = [],
  ) {
    if (active.current) return;
    const abort = new AbortController();
    active.current = abort;
    const check = () => abort.signal.throwIfAborted();
    setModal(undefined);
    setError("");
    setDrop(false);
    const previous = current?.job;
    let working: Job | undefined;
    try {
      let settings: Config | undefined;
      if (mode === "files") {
        const all = files.reduce((s, f) => s + f.size, 0);
        let bytes = 0;
        setProgress({
          title: "Importing videos",
          message: files[0].name,
          step: -1,
          percent: 0,
        });
        working = await request<Job>("/api/jobs", {});
        for (const [i, f] of files.entries()) {
          check();
          const show = (n: number) =>
            setProgress({
              title: "Importing " + (i + 1) + " of " + files.length,
              message: f.name + " · " + fmt(bytes + n) + " of " + fmt(all),
              step: -1,
              percent: Math.round((100 * (bytes + n)) / (all || 1)),
            });
          show(0);
          await upload(working, f, show, abort.signal);
          bytes += f.size;
        }
        check();
        working = await request<Job>(base(working) + "/analyze", {});
      } else if (mode === "restore" && sessionStorage.getItem(remember)) {
        try {
          const saved = JSON.parse(sessionStorage.getItem(remember)!);
          working = await request<Job>(
            "/api/jobs/" + encodeURIComponent(saved.id),
          );
          settings = saved.config;
        } catch {
          sessionStorage.removeItem(remember);
        }
      }
      if (!working) working = await request<Job>("/api/demo");
      while (working.state === "working") {
        check();
        setProgress({
          title: working.phase,
          message: working.message,
          percent: working.progress,
          step: working.step,
        });
        await new Promise((r) => setTimeout(r, 500));
        check();
        working = await request<Job>(base(working));
      }
      check();
      if (working.state !== "ready")
        throw new Error(working.error || "Cannot open this library.");
      const c = settings ?? initial(working);
      const p = await request<Plan>(base(working) + "/plan", c);
      const skipped = c.remove.length
        ? (await request<Review>(base(working) + "/review", c)).risk.length -
          c.keep.length
        : 0;
      check();
      setDraft(undefined);
      setCurrent({ job: working, plan: p, config: c, skipped });
      if (previous?.id !== working.id) closeJob(previous);
      page(false);
      setScreen(mode === "files" ? "result" : "home");
    } catch (e) {
      if (!abort.signal.aborted) setError((e as Error).message);
      else if (!previous)
        setError("Canceled. Open the sample library to try again.");
      if (working?.id !== previous?.id) closeJob(working);
    } finally {
      setProgress(undefined);
      active.current = null;
    }
  }
  function importFiles(files: FileList | null) {
    if (files?.length) void openLibrary("files", Array.from(files));
  }
  async function update(
    c: Config,
    skip = skipped ?? 0,
    fromLast = false,
    showResult = false,
  ) {
    if (!job) return;
    const id = ++generation.current;
    setError("");
    setDraft(c);
    try {
      if (!fromLast) await new Promise((r) => setTimeout(r, 65));
      if (id !== generation.current) return;
      const p = await request<Plan>(base(job) + "/plan", c);
      if (id !== generation.current) return;
      setCurrent({ config: c, job, skipped: skip, plan: p });
      if (fromLast) page(false);
      if (showResult) {
        setScreen("result");
        window.scrollTo(0, 0);
      }
    } catch (e) {
      if (id === generation.current) {
        if (fromLast) throw e;
        setError((e as Error).message);
      }
    } finally {
      if (id === generation.current) setDraft(undefined);
    }
  }
  function home() {
    page(false);
    setScreen("home");
  }
  function ask(text: string) {
    if (!job || !config || draft) return;
    const goal = parseGoal(text);
    if (goal.action === "last" || goal.action === "duplicates")
      return page(true);
    if (goal.action === "browse") return setModal("import");
    if (goal.action === "protected") return page(false);
    if (
      goal.action !== "space" ||
      goal.before ||
      goal.filter ||
      goal.limit ||
      goal.sort ||
      goal.preserveDays
    ) {
      setError(
        "Enter a target like “Free up 5 MB” or try “Last Copy” to compare footage.",
      );
      return;
    }
    void update(
      { ...config, target: goal.target ?? initial(job).target },
      skipped,
      false,
      true,
    );
  }
  const ready = !!(job && config && plan && !progress);
  const start = screen === "home" && ready;
  const preset = job?.demo
    ? ["5 MB", "10 MB", "15 MB"]
    : [0.1, 0.2, 0.3].map((part) =>
        fmt(Math.max(1000, sum(job?.items ?? []) * part)),
      );
  return (
    <div
      className={"app " + (start ? "guide-page" : "")}
      onDragOver={(e) => {
        e.preventDefault();
        if (!modal && ready && !draft) setDrop(true);
      }}
      onDragLeave={(e) => {
        if (!e.relatedTarget) setDrop(false);
      }}
      onDrop={(e) => {
        e.preventDefault();
        setDrop(false);
        if (!modal && ready && !draft) importFiles(e.dataTransfer.files);
      }}
    >
      {start ? (
        <GuideHeader last={() => page(true)} />
      ) : (
        <header>
          <div className="wrap">
            <button
              className="brand"
              aria-label="Make Room"
              disabled={!!draft}
              onClick={home}
            >
              <img src="/mark.svg" alt="" />
              Make Room
            </button>
            <nav>
              <button
                className={!last ? "current" : ""}
                disabled={!ready || !!draft}
                onClick={() => page(false)}
              >
                <SlidersHorizontal />
                Storage plan
              </button>
              <button
                className={last ? "current" : ""}
                disabled={!ready || !!draft}
                onClick={() => page(true)}
              >
                <Layers />
                Last Copy
              </button>
            </nav>
            <div className="header-end">
              <span className="local">
                <i /> Local only
              </span>
              <button
                className="secondary"
                disabled={!!progress || !!draft}
                onClick={() => setModal("import")}
              >
                <Plus /> Import videos
              </button>
            </div>
          </div>
        </header>
      )}
      <main className="wrap">
        {error && !start && (
          <div role="alert" className="warning banner">
            <CircleAlert size={20} />
            <div>{error}</div>
            <button onClick={() => setError("")} aria-label="Dismiss">
              <X size={16} />
            </button>
          </div>
        )}
        {ready && job && config && plan ? (
          <>
            {job.warnings.map((m) => (
              <p key={m} className="warning">
                {m}
              </p>
            ))}
            {start ? (
              <Guide
                info={
                  job.items.length +
                  (job.demo
                    ? " sample videos"
                    : job.items.length === 1
                      ? " imported video"
                      : " imported videos") +
                  " · " +
                  fmt(sum(job.items))
                }
                placeholder={"Free up " + preset[0]}
                ask={ask}
                pick={() => setModal("import")}
                quick={preset.map((name) => ({ name, query: name }))}
                foot="View storage plan"
                footAction={() => page(false)}
                feedback={
                  error ? (
                    <p className="hint" role="alert">
                      {error}
                    </p>
                  ) : null
                }
              />
            ) : screen === "result" ? (
              <Result
                job={job}
                plan={plan}
                onInspect={() => page(false)}
                primary={() => setModal("export")}
                other={home}
                needsReview={!!skipped}
              />
            ) : last ? (
              <LastCopy
                job={job}
                config={current!.config}
                onBack={() => page(false)}
                apply={(c, s) => update(c, s, true)}
              />
            ) : (
              <Storage
                key={job.id}
                job={job}
                config={config}
                plan={plan}
                busy={!!draft}
                skipped={skipped ?? 0}
                update={(c) => update(c)}
                onExport={() => setModal("export")}
                onLast={() => page(true)}
                reset={() => update(initial(job), 0)}
              />
            )}
            {screen === "plan" && (
              <footer>
                <span>
                  <HardDrive /> Originals stay untouched
                </span>
                {job.demo ? (
                  <a href="/api/credits" target="_blank" rel="noreferrer">
                    Sample credits
                  </a>
                ) : (
                  <button className="link" onClick={() => openLibrary("demo")}>
                    Close library & clear working files
                  </button>
                )}
              </footer>
            )}
          </>
        ) : (
          <div className="pending panel">
            {error && !progress ? (
              <>
                <h2>Couldn’t open the library</h2>
                <button className="primary" onClick={() => openLibrary("demo")}>
                  Open sample
                </button>
              </>
            ) : (
              <>
                <LoaderCircle className="spin" size={30} />
                <h2>{progress?.title ?? "Opening your library"}</h2>
                {progress && (
                  <Working
                    stage={progress.title}
                    meter={progress.percent}
                    details={progress.message}
                    caption="Keep this page open. Processing runs on your computer."
                    cancel={() => active.current?.abort()}
                  />
                )}
              </>
            )}
          </div>
        )}
      </main>
      <input
        ref={input}
        type="file"
        hidden
        multiple
        accept="video/*,.mkv,.mov,.m4v,.3gp"
        onChange={(e) => {
          importFiles(e.target.files);
          e.target.value = "";
        }}
      />
      {modal === "import" && (
        <Dialog title="Import videos" close={() => setModal(undefined)}>
          <p>
            Start a new plan with videos from this device. Pick several to
            compare footage with Last Copy.
          </p>
          <button
            className="dropzone"
            onClick={() => input.current?.click()}
            onDragOver={(e) => e.preventDefault()}
            onDrop={(e) => {
              e.preventDefault();
              e.stopPropagation();
              importFiles(e.dataTransfer.files);
            }}
          >
            <Upload />
            <strong>Choose videos</strong>
            <span>or drop your files here</span>
          </button>
          <p className="privacy">
            <LaptopMinimal />
            Your selected videos go to this computer for local processing. Close
            the library to clear its working files.
          </p>
          {!job?.demo && (
            <button
              className="secondary wide"
              onClick={() => openLibrary("demo")}
            >
              <FileVideo /> Open sample library
            </button>
          )}
        </Dialog>
      )}
      {modal === "export" && job && plan && config && (
        <Dialog title="Export videos" close={() => setModal(undefined)}>
          <Export
            job={job}
            plan={plan}
            config={config}
            skipped={skipped ?? 0}
          />
        </Dialog>
      )}
      {activeDrop && (
        <div className="drop">
          <Upload />
          Drop to start a new plan
        </div>
      )}
    </div>
  );
}
createRoot(document.getElementById("root")!).render(
  onPhone ? <Android Dialog={Dialog} /> : <App />,
);
