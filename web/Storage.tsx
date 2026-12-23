import { useState } from "react";
import {
  ArrowRight,
  ArrowUpRight,
  CircleCheck,
  CirclePlay,
  Download,
  Shield,
  ShieldCheck,
  Layers,
  X,
  CircleAlert,
  Info,
  ChevronRight,
  ChevronLeft,
  RotateCcw,
} from "lucide-react";
import {
  type Job,
  type Config,
  type Plan,
  type Video,
  count,
  fmt,
  media,
  title,
  time,
  toggle,
} from "./lib";
import Player from "./Player";
import { onPhone } from "./device";

type Props = {
  job: Job;
  config: Config;
  plan: Plan;
  busy: boolean;
  skipped: number;
  update: (c: Config) => void;
  onExport: () => void;
  onLast: () => void;
  reset: () => void;
};
function Target({
  config,
  plan,
  update,
  busy,
}: Pick<Props, "config" | "plan" | "update" | "busy">) {
  const [help, setHelp] = useState(false);
  const unit = plan.total >= 2e9 ? 1e9 : plan.total >= 1e6 ? 1e6 : 1000;
  const label = unit === 1e9 ? "GB" : unit === 1e6 ? "MB" : "KB";
  const max = Math.max(plan.maximum, config.target, 1);
  const step = 10 ** Math.max(0, Math.floor(Math.log10(max)) - 2);
  const change = (n: number) =>
    update({
      ...config,
      target: Math.min(plan.total, Math.max(0, Math.round(n))),
    });
  const [editing, setEditing] = useState<string | null>(null);
  const value =
    editing ?? String(Number((config.target / unit).toPrecision(4)));
  const pct = Math.max(0, Math.round((100 * plan.saved) / plan.total));
  return (
    <div className="panel target">
      <div className="flexline">
        <h2>Space to free up</h2>
        <button
          className="icon"
          aria-label="How targets work"
          aria-expanded={help}
          onClick={() => setHelp(!help)}
        >
          <Info size={17} />
        </button>
      </div>
      {help && (
        <p>
          Choose a minimum saving. We compare actual file sizes and image
          similarity, then pick a combination that meets your goal while
          prioritizing the lowest-scoring videos.
        </p>
      )}
      <div className="targetnum">
        <input
          aria-label={"Target in " + label}
          inputMode="decimal"
          value={value}
          style={{ width: Math.max(1, value.length) + 0.1 + "ch" }}
          onFocus={(e) => {
            setEditing(value);
            e.currentTarget.select();
          }}
          onChange={(e) => {
            const val = e.target.value.replace(",", ".");
            if (/^\d{0,6}(\.\d{0,4})?$/.test(val)) {
              setEditing(val);
              if (isFinite(+val)) change(+val * unit);
            }
          }}
          onBlur={() => setEditing(null)}
          onKeyDown={(e) => {
            if (e.key === "Enter") e.currentTarget.blur();
          }}
        />
        <span>{label}</span>
      </div>
      <input
        className="budget"
        type="range"
        aria-label="Space to free up"
        min={0}
        max={Math.ceil(max / step)}
        step={1}
        value={Math.min(
          Math.ceil(max / step),
          Math.round(config.target / step),
        )}
        onChange={(e) => change(Math.min(max, Number(e.target.value) * step))}
        style={{
          background:
            "linear-gradient(to right,var(--green) " +
            (100 * config.target) / max +
            "%, var(--rail) 0)",
        }}
      />
      <div className="flexline endpoints">
        <span>0 {label}</span>
        <button
          className="link"
          onClick={() => change(Math.max(0, plan.maximum))}
        >
          Max {fmt(Math.max(0, plan.maximum), 2)}
        </button>
      </div>
      <div className="summary">
        <div className="flexline">
          <span>Original size</span>
          <b>{fmt(plan.total, 2)}</b>
        </div>
        <div className="flexline">
          <span>After export</span>
          <b>{fmt(plan.output, 2)}</b>
        </div>
        <div
          className={
            "result " + (!plan.feasible || plan.saved < 0 ? "unable" : "")
          }
          aria-live="polite"
        >
          {plan.feasible && plan.saved >= 0 ? <CircleCheck /> : <CircleAlert />}
          <strong>
            {busy
              ? "Calculating…"
              : plan.saved < 0
                ? fmt(-plan.saved, 2) + " larger"
                : (plan.feasible ? "Save " : "Max ") + fmt(plan.saved, 2)}
          </strong>
          <span>{pct}%</span>
        </div>
        {!plan.feasible && (
          <p>
            {config.protected.length
              ? "Unprotect a video or lower the target."
              : "This is the most these settings can save."}
          </p>
        )}
      </div>
    </div>
  );
}
export default function Storage({
  job,
  config,
  plan,
  update,
  onExport,
  onLast,
  busy,
  skipped,
  reset,
}: Props) {
  const items = job.items;
  const changed = items.filter((v) => plan.choices[v.id] > 0);
  const overlap = items.filter((v) => v.overlap > 0);
  const [move, setMove] = useState<{
    name: string;
    previous: Record<string, number>;
    id: string;
  }>();
  const [selected, setSelected] = useState(
    (changed[0] ?? items.find((v) => !config.remove.includes(v.id)) ?? items[0])
      .id,
  );
  const [reel, setReel] = useState<{ list: Video[]; i: number; run: number }>();
  const video = reel
    ? reel.list[reel.i]
    : items.find((v) => v.id === selected)!;
  const option = video.options[plan.choices[video.id]];
  const excluded = config.remove.includes(video.id);
  const locked = config.protected.includes(video.id);
  const review = (i: number, list = reel?.list ?? changed) => {
    if (i < 0 || i >= list.length) {
      setReel(undefined);
      return;
    }
    setSelected(list[i].id);
    setReel({ list, i, run: performance.now() });
  };
  const shifted = move
    ? items.filter(
        (v) => v.id !== move.id && move.previous[v.id] !== plan.choices[v.id],
      )
    : [];
  const protect = (v: Video) => {
    setMove(
      config.protected.includes(v.id)
        ? undefined
        : { previous: plan.choices, name: title(v), id: v.id },
    );
    setReel(undefined);
    update({ ...config, protected: toggle(config.protected, v.id) });
  };
  const start = Math.max(
    0,
    Math.min(video.duration - 3, (option?.worst ?? 0) - 1.5),
  );
  const pin = (v: Video, main = false) => {
    const pinned = config.protected.includes(v.id);
    return (
      <button
        className={"pin " + (pinned ? "locked" : "")}
        onClick={() => protect(v)}
        aria-pressed={pinned}
        aria-label={
          (pinned ? "Unprotect " : "Protect ") +
          (main ? "current video" : title(v))
        }
        title={pinned ? "Allow optimization" : "Keep this original"}
      >
        {pinned ? <ShieldCheck /> : <Shield />}
      </button>
    );
  };
  return (
    <>
      <div className="pagehead">
        <div>
          <div className="headtitle">
            <h1>Storage plan</h1>
            {job.demo && <span className="sample">Sample library</span>}
          </div>
          <p>
            {count(items.length, "video")} <span className="dot">·</span>{" "}
            {fmt(plan.total, 2)} total
          </p>
        </div>
        <div className="actions">
          <button
            className="secondary reset"
            onClick={() => {
              setReel(undefined);
              setMove(undefined);
              reset();
            }}
            title="Reset plan"
            aria-label="Reset plan"
          >
            <RotateCcw />
          </button>
          <button
            className="primary"
            disabled={busy || !plan.entries.length}
            onClick={onExport}
          >
            <Download />{" "}
            {onPhone ? (
              "Save plan"
            ) : (
              <>
                Export<span className="long"> videos</span>
              </>
            )}
          </button>
        </div>
      </div>
      <div className="storage">
        <section className="preview">
          <Player
            key={video.id + "-" + (reel?.run ?? 0)}
            job={job}
            video={video}
            option={option}
            from={reel ? start : 0}
            to={reel ? Math.min(video.duration, start + 3) : video.duration}
            auto={!!reel}
            onFinish={() => {
              if (reel && reel.i < reel.list.length - 1) review(reel.i + 1);
            }}
          />
          <div className="video-info">
            <div className="truncate">
              <h2>{title(video)}</h2>
              <p>
                {reel
                  ? "Largest measured difference at " + time(option.worst, true)
                  : excluded
                    ? "Left out of export"
                    : locked
                      ? "Protected original"
                      : video.width +
                        " × " +
                        video.height +
                        " · " +
                        video.codec.toUpperCase() +
                        " · " +
                        time(video.duration)}
              </p>
            </div>
            {reel ? (
              <div className="reel-actions">
                <button
                  aria-label="Previous change"
                  disabled={reel.i === 0}
                  onClick={() => review(reel.i - 1)}
                >
                  <ChevronLeft />
                </button>
                {reel.i + 1} / {reel.list.length}
                <button
                  aria-label="Next change"
                  disabled={reel.i === reel.list.length - 1}
                  onClick={() => review(reel.i + 1)}
                >
                  <ChevronRight />
                </button>
                {pin(video, true)}
                <button
                  aria-label="Close review"
                  onClick={() => setReel(undefined)}
                >
                  <X />
                </button>
              </div>
            ) : excluded ? (
              <button className="link" onClick={onLast}>
                Edit in Last Copy <ArrowRight />
              </button>
            ) : (
              <div className="quick">
                {pin(video, true)}
                <button
                  className="secondary review-button"
                  disabled={!changed.length || busy}
                  onClick={() => review(0)}
                >
                  <CirclePlay /> Review changes
                </button>
              </div>
            )}
          </div>
          {video.skip_reason && !excluded && (
            <p className="note">{video.skip_reason}</p>
          )}
          {video.preview !== video.id && (
            <p className="note">
              This preview uses a compatible copy for playback.
            </p>
          )}
        </section>
        <Target
          plan={plan}
          config={config}
          busy={busy}
          update={(c) => {
            setReel(undefined);
            setMove(undefined);
            update(c);
          }}
        />
        <section className="library panel">
          <div className="flexline">
            <h2>
              Your videos <span className="badge">{items.length}</span>
            </h2>
            <span className="key">
              <Shield size={15} /> Protect to keep original
            </span>
          </div>
          {move && !busy && config.protected.includes(move.id) && (
            <p className="shift" role="status">
              <b>{move.name}</b> stays at original quality.{" "}
              {shifted.length > 0
                ? "Adjusted " +
                  count(shifted.length, "other video") +
                  " for this target."
                : ""}
            </p>
          )}
          <div className="rows">
            {items.map((v) => {
              const out = v.options[plan.choices[v.id]];
              return (
                <div
                  className={"video-row " + (video === v ? "active" : "")}
                  key={v.id}
                >
                  <button
                    className="pick"
                    aria-pressed={video === v}
                    onClick={() => {
                      setReel(undefined);
                      setSelected(v.id);
                      if (window.innerWidth < 850)
                        document.querySelector(".preview")?.scrollIntoView({
                          behavior: "smooth",
                          block: "center",
                        });
                    }}
                  >
                    <div className="thumb">
                      {v.thumb && <img src={media(job, v.thumb)} alt="" />}
                      <span>{time(v.duration)}</span>
                    </div>
                    <div className="truncate">
                      <b>{title(v)}</b>
                      <small>
                        {!out
                          ? "Excluded"
                          : config.protected.includes(v.id)
                            ? "Protected"
                            : out.crf
                              ? "Optimized"
                              : "Original"}
                      </small>
                    </div>
                    <div className="sizes">
                      {out?.crf ? (
                        <>
                          <span>{fmt(v.size)}</span>
                          <ArrowRight size={14} />
                        </>
                      ) : null}
                      <b>{out ? fmt(out.size) : "—"}</b>
                    </div>
                  </button>
                  {out ? (
                    pin(v)
                  ) : (
                    <button
                      className="pin"
                      aria-label={"Edit " + title(v) + " exclusion"}
                      onClick={onLast}
                    >
                      <Layers />
                    </button>
                  )}
                </div>
              );
            })}
          </div>
        </section>
        <aside className="side">
          {(!onPhone || (items.length > 1 && items.length <= 8)) && (
          <button className="last-card" onClick={onLast}>
            <div className="stack">
              {(overlap.length ? overlap : items)
                .slice(0, 3)
                .reverse()
                .map((v, i) => (
                  <div
                    key={v.id}
                    style={{
                      transform:
                        "rotate(" +
                        [-11, -1, 10][i] +
                        "deg) translate(" +
                        [-13, 0, 13][i] +
                        "px," +
                        [-2, 4, 8][i] +
                        "px)",
                    }}
                  >
                    {v.thumb && <img src={media(job, v.thumb)} alt="" />}
                  </div>
                ))}
            </div>
            <h2>
              <Layers /> Last Copy
            </h2>
            <p>
              {config.remove.length
                ? count(config.remove.length, "video") +
                  " excluded. " +
                  count(plan.rescues.length, "moment") +
                  " rescued."
                : overlap.length
                  ? count(overlap.length, "video") +
                    " share footage. See what you’d lose before leaving any out."
                  : "Check what you’d lose before leaving videos out of your export."}
            </p>
            <strong>
              {config.remove.length ? "Review selection" : "Check for overlaps"}{" "}
              <ArrowUpRight size={17} />
            </strong>
          </button>
          )}
          {config.remove.length > 0 && (
            <div className="panel rescue-cost">
              <h2>Last Copy savings</h2>
              <div className="flexline">
                <span>Left out</span>
                <b>
                  {fmt(
                    items
                      .filter((v) => config.remove.includes(v.id))
                      .reduce((s, v) => s + v.size, 0),
                    2,
                  )}
                </b>
              </div>
              <div className="flexline">
                <span>Added back</span>
                <b>
                  {fmt(
                    plan.rescues.reduce((s, r) => s + r.size, 0),
                    2,
                  )}
                </b>
              </div>
              {plan.rescues.map((r) =>
                onPhone ? (
                  <p key={r.key}>
                    {r.name} · {fmt(r.size)}
                  </p>
                ) : (
                  <a
                    key={r.key}
                    title={"Download " + r.name}
                    download={r.name}
                    href={
                      media(job, r.key) +
                      "?download=" +
                      encodeURIComponent(r.name)
                    }
                  >
                    <Download size={14} />
                    {r.name}
                  </a>
                ),
              )}
            </div>
          )}
          {skipped > 0 && (
            <p className="warning">
              {count(skipped, "unmatched moment")} excluded.
            </p>
          )}
          {config.protected.length > 0 && (
            <div className="protected">
              <ShieldCheck size={18} />
              {count(config.protected.length, "video")} protected
            </div>
          )}
        </aside>
      </div>
    </>
  );
}
