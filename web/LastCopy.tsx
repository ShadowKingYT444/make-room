import { useEffect, useState } from "react";
import {
  ArrowLeft,
  ArrowRight,
  Check,
  CheckCircle2,
  CirclePlay,
  Layers,
  LockKeyhole,
  Volume2,
  Film,
  ScanLine,
  LoaderCircle,
} from "lucide-react";
import {
  type Job,
  type Review,
  type Config,
  type Segment,
  request,
  base,
  count,
  fmt,
  media,
  sec,
  time,
  title,
  toggle,
} from "./lib";
import Player from "./Player";
import { onPhone } from "./device";

type Props = {
  job: Job;
  config: Config;
  checkFirst?: boolean;
  start?: string[];
  unlock?: (id: string) => Promise<boolean>;
  onBack: () => void;
  apply: (c: Config, skipped: number) => Promise<void>;
};
export default function LastCopy({
  job,
  config,
  onBack,
  apply,
  checkFirst,
  start: first,
  unlock,
}: Props) {
  const items = job.items;
  const get = (id: string) => items.find((v) => v.id === id)!;
  const pick = items
    .filter((v) => !config.protected.includes(v.id) && v.overlap > 0)
    .sort((a, b) => b.size - a.size)[0];
  const [remove, setRemove] = useState(
    config.remove.length
      ? config.remove
      : first
        ? first
        : checkFirst && items.length >= 2
        ? [items[0].id]
        : job.demo && pick
          ? [pick.id]
          : [],
  );
  const [review, setReview] = useState<Review>(),
    [keep, setKeep] = useState<string[]>([]);
  const [focus, setFocus] = useState<{
    id: string;
    part: Segment;
    run?: boolean;
    copy?: boolean;
    stamp: number;
  }>();
  const [progress, setProgress] = useState(0);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [confirm, setConfirm] = useState(false),
    [opened, setOpened] = useState<string[]>([]);
  const select = (id: string, part: Segment, run = false, copy = false) =>
    setFocus({ id, part, run, copy, stamp: performance.now() });
  useEffect(() => {
    let active = true;
    let processing = true;
    setProgress(0);
    if (onPhone) window.roomComparison = setProgress;
    setReview(undefined);
    setFocus(undefined);
    setError("");
    setConfirm(false);
    request<Review>(base(job) + "/review", { remove })
      .then((r) => {
        if (!active) return;
        setReview(r);
        setKeep(
          remove === config.remove ? config.keep : r.risk.map((p) => p.key),
        );
        const risk = r.risk[0];
        if (risk) select(risk.id, risk, onPhone);
        else if (remove.length) select(remove[0], r.files[remove[0]][0]);
      })
      .catch((e) => active && setError(e.message))
      .finally(() => {
        processing = false;
      });
    return () => {
      active = false;
      if (onPhone) {
        window.roomComparison = undefined;
        if (processing) window.Room?.stop();
      }
    };
  }, [remove]);
  function inspect(id: string, p: Segment, copy = false) {
    select(id, p, false, copy);
    if (window.innerWidth < 850)
      document
        .querySelector(".reel")
        ?.scrollIntoView({ behavior: "smooth", block: "start" });
  }
  const part = focus?.part,
    source = part?.source ? get(part.source) : null;
  const viewing = focus && (focus.copy && source ? source : get(focus.id));
  const start = part ? (focus.copy ? (part.other_start ?? 0) : part.start) : 0;
  const skipped = (review?.risk.length ?? 0) - keep.length;
  async function submit() {
    if (!review || busy) return;
    if (skipped && !confirm) {
      setConfirm(true);
      return;
    }
    setBusy(true);
    setError("");
    try {
      await apply({ ...config, remove, keep }, skipped);
    } catch (e) {
      setError((e as Error).message);
      setBusy(false);
    }
  }
  function advance() {
    if (!review || !focus?.run) return;
    const next =
      review.risk[
        review.risk.indexOf(focus.part as Review["risk"][number]) + 1
      ];
    if (next) select(next.id, next, true);
  }
  const inReel =
    focus && review?.risk.includes(focus.part as Review["risk"][number]);
  if (onPhone) {
    const lead = remove[0] ? get(remove[0]) : undefined;
    const kept = items.filter((v) => !remove.includes(v.id));
    const left = kept.length + keep.length;
    const isLocked = (id: string) =>
      config.protected.includes(id) ||
      (!opened.includes(id) && !!(get(id) as { locked?: boolean }).locked);
    const lockedPick = remove.find(isLocked);
    const weaker =
      !!review &&
      Object.entries(review.files).some(([id, parts]) =>
        parts.some(
          (p) =>
            p.source &&
            get(p.source).width * get(p.source).height <
              get(id).width * get(id).height * 0.9,
        ),
      );
    return (
      <div className="fold">
        <h1 className={review?.risk.length ? "alone" : ""}>
          {!lead
            ? "Pick a video to check"
            : error
              ? "Couldn’t compare these"
              : !review
                ? "Comparing every moment"
                : review.risk.length
                  ? count(Number(review.duration.toFixed(1)), "second") +
                    (remove.length > 1
                      ? " exist nowhere else"
                      : " exist only in this video")
                  : weaker
                    ? "Only a lower-quality copy stays"
                    : "Nothing would be lost"}
        </h1>
        <p>
          {!lead
            ? "Tick a video below to see what you would lose without it."
            : "If you delete " +
              (remove.length > 1
                ? count(remove.length, "video")
                : "“" + title(lead) + "”") +
              (review && !review.risk.length
                ? ", its moments stay in the videos you keep."
                : ", here is what would be gone for good.")}
        </p>
        {!review && !error && lead && (
          <div className="fold-wait">
            {lead.thumb && <img src={media(job, lead.thumb)} alt="" />}
            <div className="meter">
              <div style={{ width: Math.max(3, progress) + "%" }} />
            </div>
            <span>Checking picture and sound · {progress}%</span>
          </div>
        )}
        {review && viewing && focus && part && (
          <Player
            key={focus.stamp}
            video={viewing}
            job={job}
            heading={
              part.kind === "audio" && !focus.copy
                ? "Only sound like this"
                : part.kind === "unique"
                  ? "Only copy"
                  : focus.copy
                    ? "Also in " + title(viewing)
                    : "Safe in " + title(source!)
            }
            from={start}
            to={Math.min(viewing.duration, start + part.end - part.start)}
            auto={focus.run}
            sound
            onFinish={advance}
          />
        )}
        {review &&
          Object.entries(review.files).map(([id, parts]) => (
            <div className="fold-map" key={id}>
              <div className="fold-row main">
                <small>{title(get(id))}</small>
                <div>
                  {parts.map((p) => (
                    <button
                      key={p.start}
                      style={{ flex: p.end - p.start }}
                      className={
                        p.kind + (p === focus?.part ? " selected" : "")
                      }
                      aria-label={
                        (p.kind === "unique"
                          ? "Only copy"
                          : p.kind === "audio"
                            ? "Only sound"
                            : "Safe") +
                        " at " +
                        time(p.start)
                      }
                      onClick={() => select(id, p, true)}
                    />
                  ))}
                </div>
              </div>
              {kept
                .filter((v) => parts.some((p) => p.source === v.id))
                .map((v) => (
                  <div className="fold-row" key={v.id}>
                    <small>{title(v)}</small>
                    <div>
                      {parts.map((p) => (
                        <i
                          key={p.start}
                          style={{ flex: p.end - p.start }}
                          className={
                            p.source === v.id
                              ? p.kind === "audio"
                                ? "silent"
                                : "has"
                              : ""
                          }
                        />
                      ))}
                    </div>
                  </div>
                ))}
            </div>
          ))}
        {review && !!lead && (
          <div className="fold-key">
            <span>Safe elsewhere</span>
            <span>Only copy</span>
            <span>Only sound</span>
          </div>
        )}
        <details open={!lead}>
          <summary>
            {remove.length
              ? "Deleting " + remove.length + ", keeping " + kept.length
              : "Videos to compare"}
          </summary>
          {items.map((v) => {
            const locked = isLocked(v.id);
            return (
              <label key={v.id} className="fold-pick">
                {v.thumb && <img src={media(job, v.thumb)} alt="" />}
                <div>
                  <b>{title(v)}</b>
                  <small>
                    {fmt(v.size)} · {time(v.duration)}
                    {locked ? " · Protected" : ""}
                  </small>
                </div>
                <input
                  type="checkbox"
                  aria-label={"Delete " + title(v)}
                  checked={remove.includes(v.id)}
                  disabled={busy}
                  onChange={() => setRemove(toggle(remove, v.id))}
                />
              </label>
            );
          })}
        </details>
        {review && !!lead && (
          <p className="fine">
            Checks the first minute of each video. Anything after that counts as
            an only copy. Watch the clips before you delete anything.
          </p>
        )}
        {error && (
          <p className="warning" role="alert">
            {error}
          </p>
        )}
        {review && !!lead && (
          <div className="batch-bar">
            {lockedPick && unlock ? (
              <button
                className="secondary wide"
                disabled={busy}
                onClick={async () => {
                  if (await unlock(lockedPick))
                    setOpened([...opened, lockedPick]);
                }}
              >
                <LockKeyhole /> Unlock “{title(get(lockedPick))}”
              </button>
            ) : (
            <button
              className="primary wide"
              disabled={busy || !left}
              onClick={submit}
            >
              {busy
                ? "Saving those moments…"
                : !left
                  ? "Keep at least one video"
                  : keep.length
                    ? "Keep " +
                      (keep.length === 1
                        ? "this moment"
                        : "these " + keep.length + " moments") +
                      ", drop the rest"
                    : "Drop " + count(remove.length, "video")}
              <ArrowRight />
            </button>
            )}
          </div>
        )}
      </div>
    );
  }
  return (
    <>
      <div className="pagehead">
        <div>
          <h1>Last Copy</h1>
          <p>
            {onPhone
              ? "Compares the first minute of the selected videos. Unchecked footage after that is treated as at risk."
              : "See what would disappear if you left videos out of the export."}
          </p>
        </div>
        {!onPhone && (
          <button className="secondary back" onClick={onBack}>
            <ArrowLeft /> Storage plan
          </button>
        )}
      </div>
      <div className="last-layout">
        <aside className="panel exclusions">
          <h2>{onPhone ? "Check before removing" : "Leave out of export"}</h2>
          <p>
            {onPhone
              ? "Select a video to compare it with the others in this batch. Your originals stay untouched."
              : "Select videos to check against the rest of your library. Your originals stay untouched."}
          </p>
          <div className="options">
            {items.map((v) => {
              const locked = config.protected.includes(v.id);
              return (
                <label
                  key={v.id}
                  className={
                    "file-option " + (remove.includes(v.id) ? "chosen" : "")
                  }
                >
                  <input
                    type="checkbox"
                    checked={remove.includes(v.id)}
                    disabled={locked || busy}
                    onChange={() => setRemove(toggle(remove, v.id))}
                  />
                  {v.thumb && <img src={media(job, v.thumb)} alt="" />}
                  <div>
                    <b>{title(v)}</b>
                    <small>
                      {locked
                        ? "Protected"
                        : fmt(v.size) +
                          (v.overlap > 0
                            ? " · " + sec(v.overlap) + " overlap"
                            : onPhone
                              ? ""
                              : " · No match")}
                    </small>
                  </div>
                  {locked && <LockKeyhole size={15} />}
                </label>
              );
            })}
          </div>
          <div className="flexline">
            <span>{count(remove.length, "video")} selected</span>
            <button
              className="link"
              disabled={!remove.length || busy}
              onClick={() => setRemove([])}
            >
              Clear
            </button>
          </div>
        </aside>
        <section className="reel">
          {review && remove.length > 0 && (
            <>
              <div className="reel-top">
                <div>
                  <h2>
                    {review.risk.length
                      ? sec(review.duration) + " at risk"
                      : "All moments matched"}
                  </h2>
                  <p>
                    {review.risk.length
                      ? "No matching picture or sound found elsewhere."
                      : "Check each match before relying on it."}
                  </p>
                </div>
                {!!review.risk.length && (
                  <button
                    className="primary"
                    onClick={() =>
                      select(review.risk[0].id, review.risk[0], true)
                    }
                  >
                    <CirclePlay /> Play loss reel
                  </button>
                )}
              </div>
              {viewing && focus && part && (
                <>
                  <Player
                    key={focus.stamp}
                    video={viewing}
                    job={job}
                    heading={
                      focus.copy
                        ? "Matching copy"
                        : part.kind === "audio"
                          ? "Sound at risk"
                          : part.kind === "unique"
                            ? "Footage at risk"
                            : "Source video"
                    }
                    from={start}
                    to={Math.min(
                      viewing.duration,
                      start + part.end - part.start,
                    )}
                    auto={focus.run}
                    sound
                    onFinish={advance}
                  />
                  <div className="focus-caption">
                    <b>
                      {title(viewing)} · {time(start, true)} –{" "}
                      {time(start + part.end - part.start, true)}
                    </b>
                    {source && (
                      <button
                        className="link"
                        onClick={() =>
                          select(focus.id, part, false, !focus.copy)
                        }
                      >
                        {focus.copy
                          ? "View source"
                          : "Compare " + title(source)}{" "}
                        <ArrowRight size={14} />
                      </button>
                    )}
                    {inReel && !source && <span>Only recognized copy</span>}
                  </div>
                </>
              )}
              <div className="panel map">
                <div className="flexline">
                  <h2>Where it survives</h2>
                  <div className="legend">
                    <span>Matched</span>
                    <span>Video at risk</span>
                    <span>Sound at risk</span>
                  </div>
                </div>
                {Object.entries(review.files).map(([id, parts]) => (
                  <div className="track" key={id}>
                    <div className="flexline">
                      <b>{title(get(id))}</b>
                      <small>{time(get(id).duration, true)}</small>
                    </div>
                    <div className="intervals">
                      {parts.map((p) => {
                        const msg =
                          p.kind === "unique"
                            ? "Footage at risk"
                            : p.kind === "audio"
                              ? "Sound at risk"
                              : (p.kind === "shared"
                                  ? "In reel from "
                                  : "Matches ") + title(get(p.source!));
                        return (
                          <button
                            key={p.start}
                            className={
                              p.kind + (p === focus?.part ? " selected" : "")
                            }
                            style={{ flex: p.end - p.start }}
                            aria-label={msg + " at " + time(p.start, true)}
                            title={
                              msg +
                              " · " +
                              time(p.start, true) +
                              " – " +
                              time(p.end, true)
                            }
                            onClick={() => inspect(id, p)}
                          />
                        );
                      })}
                    </div>
                    <div className="sources">
                      {parts
                        .filter((p) => p.source)
                        .map((p) => (
                          <button
                            key={p.start}
                            className="link"
                            onClick={() => inspect(id, p, true)}
                          >
                            {time(p.start, true)}–{time(p.end, true)}{" "}
                            <ArrowRight size={12} />
                            {p.kind === "shared" ? "Reel · " : ""}
                            {title(get(p.source!))}
                            {get(p.source!).height < get(id).height
                              ? " (lower resolution)"
                              : ""}
                            {p.kind === "audio" ? " (picture only)" : ""}
                          </button>
                        ))}
                    </div>
                  </div>
                ))}
                <p>
                  Matches are estimates. Check the footage and keep a backup,
                  especially for edits and quiet sounds.
                </p>
              </div>
            </>
          )}
          {review && !remove.length && (
            <div className="panel empty">
              <ScanLine size={34} />
              <h2>Choose a video to check</h2>
              <p>
                Select one or more videos to see which moments have a match in
                the files you keep.
              </p>
            </div>
          )}
          {!review && !error && (
            <div className="empty">
              <LoaderCircle className="spin" />
              {onPhone && (
                <>
                  <p>Comparing picture and sound · {progress}%</p>
                  <button className="link" onClick={() => window.Room?.stop()}>
                    Cancel comparison
                  </button>
                </>
              )}
            </div>
          )}
        </section>
        <aside className="panel rescue">
          <h2>
            <Layers size={19} /> Rescue moments
          </h2>
          <p>
            {onPhone
              ? "All at-risk moments must stay in the plan before you can replace an original."
              : "Checked moments go into the export as separate videos with sound when available."}
          </p>
          {review?.risk.map((p) => (
            <div
              key={p.key}
              className={"moment " + (focus?.part === p ? "now" : "")}
            >
              <button onClick={() => inspect(p.id, p)}>
                {p.kind === "audio" ? <Volume2 /> : <Film />}
                <div>
                  <b>
                    {p.kind === "audio"
                      ? "Missing sound"
                      : get(p.id).audio
                        ? "Video & sound"
                        : "Missing video"}
                  </b>
                  <small>
                    {title(get(p.id))} · {time(p.start, true)}–
                    {time(p.end, true)}
                  </small>
                </div>
              </button>
              <input
                type="checkbox"
                checked={keep.includes(p.key)}
                aria-label={
                  "Rescue " + title(get(p.id)) + " at " + time(p.start, true)
                }
                disabled={busy || onPhone}
                onChange={() => {
                  setKeep(toggle(keep, p.key));
                  setConfirm(false);
                }}
              />
            </div>
          ))}
          {confirm && (
            <p className="warning">
              {count(skipped, "moment")} with no recognized match will be left
              out. Keep the originals backed up.
            </p>
          )}
          {error && (
            <p className="warning" role="alert">
              {error}
            </p>
          )}
          <button
            className="primary wide"
            disabled={
              busy ||
              !review ||
              (!remove.length && !config.remove.length) ||
              (remove.length === items.length && !keep.length)
            }
            onClick={submit}
          >
            {busy ? (
              <>
                <LoaderCircle className="spin" /> Measuring clips…
              </>
            ) : confirm ? (
              "Apply without " + count(skipped, "moment")
            ) : keep.length ? (
              <>
                <Check /> Rescue {count(keep.length, "moment")} & apply
              </>
            ) : remove.length ? (
              "Apply selection"
            ) : (
              "Restore all videos"
            )}
          </button>
          {remove.length === items.length && !keep.length && (
            <p>Select at least one file or moment to keep.</p>
          )}
        </aside>
      </div>
    </>
  );
}
