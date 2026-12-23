import { useState, type ReactNode } from "react";
import { ArrowUp, ChevronRight, Repeat2, ShieldCheck } from "lucide-react";
import { count, fmt } from "./lib";

type Row = { icon: ReactNode; name: string; go: () => void };
type Props = {
  free: number;
  capacity: number;
  total: number;
  videos: number;
  ask: (text: string) => void;
  notice?: ReactNode;
  waiting?: { bytes: number; originals: string[] };
  finish: () => void;
  repeats: () => void;
  rows: Row[];
  locked: () => void;
};
/** The phone's first screen: how full it is, one tap to a goal, and the four tools. */
export default function Home(p: Props) {
  const [typing, setTyping] = useState(false),
    [text, setText] = useState("");
  const [amount, unit] = fmt(p.free).split(" ");
  const share = (n: number) => (100 * n) / Math.max(1, p.capacity) + "%";
  return (
    <section className="home">
      <div className="home-brand">
        <img src="/mark.svg" alt="" />
        Make Room
      </div>
      <h1>
        {amount}
        <small>{unit} free</small>
      </h1>
      <div className="disk" aria-hidden="true">
        <i style={{ width: share(p.total) }} />
        <i style={{ width: share(p.capacity - p.free - p.total) }} />
      </div>
      <p className="disk-note">
        {count(p.videos, "video")} use {fmt(p.total)} of {fmt(p.capacity)}
      </p>
      {p.waiting && (
        <button className="home-todo" onClick={p.finish}>
          <span>
            <b>Finish freeing {fmt(p.waiting.bytes)}</b>
            Copies are saved. {count(p.waiting.originals.length, "original")}{" "}
            can go now.
          </span>
          <ChevronRight />
        </button>
      )}
      <button className="primary home-main" onClick={p.repeats}>
        <Repeat2 />
        Find repeats
      </button>
      <p className="home-main-note">
        Finds the same moment saved more than once, and plays what you’d lose.
      </p>
      <h2>Or shrink videos to free</h2>
      <div className="amounts">
        {["500 MB", "1 GB", "2 GB"].map((v) => (
          <button key={v} onClick={() => p.ask(v)}>
            {v}
          </button>
        ))}
        <button
          aria-expanded={typing}
          className={typing ? "on" : ""}
          onClick={() => setTyping(!typing)}
        >
          Other
        </button>
      </div>
      {typing && (
        <form
          className="other"
          onSubmit={(e) => {
            e.preventDefault();
            (document.activeElement as HTMLElement)?.blur();
            if (text.trim()) p.ask(text.trim());
          }}
        >
          <input
            autoFocus
            aria-label="Storage request"
            autoComplete="off"
            enterKeyHint="go"
            maxLength={180}
            placeholder="250 MB from screen recordings"
            value={text}
            onChange={(e) => setText(e.target.value)}
          />
          <button type="submit" aria-label="Start" disabled={!text.trim()}>
            <ArrowUp />
          </button>
        </form>
      )}
      {p.notice}
      <div className="tools">
        {p.rows.map((r) => (
          <button key={r.name} onClick={r.go}>
            {r.icon}
            <span>
              <b>{r.name}</b>
            </span>
            <ChevronRight />
          </button>
        ))}
      </div>
      <button className="home-lock" onClick={p.locked}>
        <ShieldCheck />
        Your 10 newest videos are protected
      </button>
    </section>
  );
}
