import { useState, type ReactNode } from "react";
import {
  ArrowUp,
  ArrowRight,
  Copy,
  Film,
  Layers,
  ShieldCheck,
  CornerUpLeft,
  ChevronRight,
  HardDrive,
  X,
} from "lucide-react";
import { count, fmt, media, type Job, type Plan } from "./lib";

export function GuideHeader({
  last,
  label = "Last Copy",
}: {
  last: () => void;
  label?: string;
}) {
  return (
    <div className="guide-top">
      <div className="brand">
        <img src="/mark.svg" alt="" />
        Make Room
      </div>
      <button className="guide-link" onClick={last}>
        <Layers />
        {label}
      </button>
    </div>
  );
}

type GuideProps = {
  info: string;
  placeholder: string;
  ask: (s: string) => void;
  pick: () => void;
  quick: { name: string; query: string; copy?: boolean }[];
  foot: string;
  footAction: () => void;
  device?: boolean;
  feedback?: ReactNode;
  children?: ReactNode;
};
export function Guide({
  info,
  placeholder,
  ask,
  pick,
  quick,
  foot,
  footAction,
  device,
  feedback,
  children,
}: GuideProps) {
  const [text, setText] = useState("");
  return (
    <section className="guide-view">
      <div className="guide-core">
        <h1>
          How much space
          <br className="short-break" /> do you need?
        </h1>
        <p className="info">{info}</p>
        <form
          className="ask-field"
          onSubmit={(e) => {
            e.preventDefault();
            (document.activeElement as HTMLElement)?.blur();
            ask(text.trim() || placeholder);
          }}
        >
          <input
            type="text"
            aria-label="Storage request"
            autoComplete="off"
            enterKeyHint="go"
            value={text}
            maxLength={180}
            placeholder={placeholder}
            onChange={(e) => setText(e.target.value)}
          />
          {text && (
            <button
              className="clear-request"
              type="button"
              onClick={() => setText("")}
              aria-label="Clear request"
            >
              <X />
            </button>
          )}
          <button type="submit" className="ask-go" aria-label="Start">
            <ArrowUp />
          </button>
        </form>
        {feedback}
        <div className="quick-goals">
          {quick.map((q) => (
            <button key={q.query} onClick={() => ask(q.query)}>
              {q.copy && <Copy />}
              {q.name}
            </button>
          ))}
        </div>
        {children}
        <button className="choose-action" onClick={pick}>
          <Film />
          {device ? "Select videos" : "Import videos"} <ChevronRight />
        </button>
      </div>
      <button className="guide-foot" onClick={footAction}>
        {device ? <ShieldCheck /> : <HardDrive />}
        {foot}
      </button>
    </section>
  );
}

export function Working({
  stage,
  meter,
  cancel,
  caption,
  details,
  extra,
  picture,
  left,
  overall,
}: {
  picture?: string;
  left?: string;
  overall?: boolean;
  stage: string;
  meter: number;
  cancel: () => void;
  caption?: string;
  details?: string;
  extra?: ReactNode;
}) {
  return (
    <div className="guide-working" role="status" aria-live="polite">
      <div className="working-panel">
        {picture && (
          <div className="work-picture">
            <img key={picture} src={picture} alt="" />
          </div>
        )}
        <h2>
          {Math.min(100, Math.round(meter))}
          <small>%</small>
        </h2>
        <p className="work-stage">
          {stage.split(" · ")[0]}
          <span>
            {details ||
              stage.split(" · ").slice(1).join(" · ") ||
              "Checking your library"}
          </span>
        </p>
        <div className="meter">
          <div style={{ width: Math.max(2, meter) + "%" }} />
        </div>
        {(left || (!overall && stage.includes(" · Video "))) && (
          <b>{left || "of this video"}</b>
        )}
        <p className="run-caption">
          {caption || "Your originals stay untouched."}
        </p>
        {extra}
        <button className="secondary" onClick={cancel}>
          Cancel
        </button>
      </div>
    </div>
  );
}

type ResultProps = {
  job: Job;
  plan: Plan;
  onInspect: () => void;
  primary: () => void;
  other: () => void;
  device?: boolean;
  saved?: boolean;
  needsReview?: boolean;
  demo?: boolean;
};
export function Result({
  demo,
  job,
  plan,
  onInspect,
  primary,
  other,
  device,
  saved,
  needsReview,
}: ResultProps) {
  const changed = job.items.filter((v) => plan.choices[v.id] !== 0);
  const valid = plan.saved > 0;
  const preview = changed.slice(0, 4);
  const folded = changed.filter((v) => plan.choices[v.id] === undefined);
  return (
    <section className="plan-answer">
      <div className="answer-art">
        {preview.length ? (
          preview.map((v, i) => (
            <img
              key={v.id}
              src={v.thumb ? media(job, v.thumb) : undefined}
              alt=""
            />
          ))
        ) : (
          <Film />
        )}
      </div>
      <p className="answer-label">
        {saved
          ? "Copies verified"
          : valid
            ? plan.feasible
              ? "Ready to save"
              : "Best available in this batch"
            : "No smaller copies"}
        {demo && valid ? " · Sample" : ""}
      </p>
      <h1>{valid ? fmt(plan.saved, 2) : "No space saved"}</h1>
      <p className="answer-detail">
        {!valid ? (
          "I couldn’t make these videos smaller and verify the results. Try a different selection."
        ) : folded.length && device && !saved ? (
          <>
            {count(folded.length, "video")} can go
            {plan.rescues.length
              ? ", because " +
                count(plan.rescues.length, "short clip") +
                (plan.rescues.length === 1 ? " keeps" : " keep") +
                " the only parts that exist nowhere else."
              : ", because every checked second is in the videos you keep."}
          </>
        ) : saved ? (
          "Your originals are still in place. Review them before sending anything to Trash."
        ) : (
          <>
            {plan.feasible ? "" : "Your goal was " + fmt(plan.target) + ". "}{" "}
            {count(changed.length, "video")} would change.{" "}
            {device
              ? "Same resolution, checked against the originals. Nothing is deleted until you say so."
              : "Your originals stay untouched."}
          </>
        )}
      </p>
      {valid && (
        <div className="answer-size">
          <b>{fmt(plan.total)}</b>
          <ArrowRight />
          <b>{fmt(plan.output)}</b>
        </div>
      )}
      <div className="answer-buttons">
        {demo && (
          <button onClick={other} className="primary wide">
            Try it on my videos <ArrowRight />
          </button>
        )}
        {valid && !needsReview && !demo && (
          <button onClick={primary} className="primary wide">
            {saved
              ? "Remove the originals"
              : device
                ? plan.rescues.length ||
                  changed.some((v) => plan.choices[v.id] === undefined)
                  ? "Save to my gallery"
                  : "Save smaller copies"
                : "Export videos"}
            <ArrowRight />
          </button>
        )}
        {!saved && (
          <button onClick={onInspect} className="secondary wide">
            {valid
              ? device && !folded.length
                ? "Compare before and after"
                : "See details"
              : "See details"}
          </button>
        )}
        {!demo && (
          <button className="subtle-link" onClick={other}>
            <CornerUpLeft />
            {saved ? "Keep both for now" : "Start over"}
          </button>
        )}
      </div>
    </section>
  );
}
