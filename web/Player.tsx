import { useEffect, useRef, useState } from "react";
import {
  ArrowLeftRight,
  Maximize,
  Minimize,
  Play,
  Pause,
  Volume2,
  VolumeX,
} from "lucide-react";
import { type Job, type Video, type Option, time, fmt, media } from "./lib";

type Props = {
  job: Job;
  video: Video;
  option?: Option;
  from?: number;
  to?: number;
  auto?: boolean;
  heading?: string;
  onFinish?: () => void;
  sound?: boolean;
};
export default function Player({
  job,
  video,
  option,
  from = 0,
  to = video.duration,
  auto = false,
  heading,
  onFinish,
  sound = false,
}: Props) {
  const original = useRef<HTMLVideoElement>(null),
    smaller = useRef<HTMLVideoElement>(null),
    box = useRef<HTMLDivElement>(null);
  const [split, setSplit] = useState(50),
    [playing, setPlaying] = useState(false),
    [muted, setMuted] = useState(!sound),
    [pos, setPos] = useState(from),
    [full, setFull] = useState(false);
  const [problem, setProblem] = useState("");
  const done = useRef(onFinish);
  done.current = onFinish;
  const compare = option && option.crf > 0;
  const end = useRef(false);
  function sync(force = false) {
    const a = original.current,
      b = smaller.current;
    if (
      a &&
      b &&
      b.readyState >= 1 &&
      (force || Math.abs(a.currentTime - b.currentTime) > 0.085)
    )
      b.currentTime = a.currentTime;
  }
  function seek(t: number) {
    end.current = false;
    if (original.current) original.current.currentTime = t;
    setPos(t);
    sync(true);
  }
  function play() {
    const a = original.current!;
    if (
      end.current ||
      a.currentTime >= to - 0.01 ||
      a.currentTime < from - 0.04
    )
      seek(from);
    a.play().catch((e) => {
      if (e.name === "NotAllowedError") {
        a.muted = true;
        setMuted(true);
        void a.play().catch(() => {});
      }
    });
  }
  function stop() {
    original.current?.pause();
    smaller.current?.pause();
  }
  useEffect(() => {
    const a = original.current!;
    const load = () => {
      seek(
        heading || auto || from > 0 ? from : Math.min(2, video.duration * 0.22),
      );
      if (auto) play();
    };
    if (a.readyState >= 1) load();
    else a.addEventListener("loadedmetadata", load, { once: true });
    const fs = () => setFull(document.fullscreenElement === box.current);
    document.addEventListener("fullscreenchange", fs);
    return () => {
      a.removeEventListener("loadedmetadata", load);
      document.removeEventListener("fullscreenchange", fs);
    };
  }, [video.id, from, to, auto, heading]);
  function finish() {
    if (end.current) return;
    end.current = true;
    stop();
    setPos(to);
    done.current?.();
  }
  useEffect(() => {
    if (!playing) return;
    let frame = 0;
    function tick() {
      const a = original.current;
      if (!a) return;
      if (a.currentTime >= to - 0.012) {
        finish();
        return;
      }
      setPos(a.currentTime);
      sync();
      frame = requestAnimationFrame(tick);
    }
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [playing, to]);
  const pct = 100 * Math.min(1, Math.max(0, (pos - from) / (to - from)));
  return (
    <div className="player" ref={box}>
      <video
        ref={original}
        src={media(job, video.preview)}
        poster={video.thumb ? media(job, video.thumb) : undefined}
        playsInline
        preload="auto"
        muted={muted}
        onPlay={() => {
          setPlaying(true);
          sync(true);
          void smaller.current?.play().catch(() => {});
        }}
        onPause={() => {
          setPlaying(false);
          smaller.current?.pause();
        }}
        onEnded={finish}
        onSeeked={() => sync()}
        onError={() =>
          setProblem(
            "Preview unavailable in this browser. Download the file to review it.",
          )
        }
      />
      {compare && (
        <video
          key={option.key}
          ref={smaller}
          src={media(job, option.key)}
          style={{ clipPath: "inset(0 0 0 " + split + "%)" }}
          playsInline
          preload="auto"
          muted
          onLoadedMetadata={() => {
            sync(true);
            if (!original.current?.paused)
              void smaller.current?.play().catch(() => {});
          }}
          onError={() =>
            setProblem("Cannot play this comparison in your browser.")
          }
        />
      )}
      <div className="shading" />
      <div className="captions">
        <span>
          {heading || "Original"}
          {!heading && <small>{fmt(video.size)}</small>}
        </span>
        {compare && (
          <span>
            Optimized <small>{fmt(option.size)}</small>
          </span>
        )}
      </div>
      {compare && (
        <>
          <div className="grip" style={{ left: split + "%" }}>
            <span>
              <ArrowLeftRight size={19} />
            </span>
          </div>
          <input
            className="split"
            aria-label="Compare original and optimized"
            type="range"
            min="0"
            max="100"
            value={split}
            onChange={(e) => setSplit(+e.target.value)}
          />
        </>
      )}
      {!compare && (
        <button
          className="tapplay"
          aria-label={playing ? "Pause video" : "Play video"}
          onClick={playing ? stop : play}
        >
          {!playing && <Play fill="currentColor" size={25} />}
        </button>
      )}
      {problem && <span className="problem">{problem}</span>}
      <div className="controls">
        <button
          aria-label={playing ? "Pause" : "Play"}
          onClick={playing ? stop : play}
        >
          {playing ? (
            <Pause size={18} fill="currentColor" />
          ) : (
            <Play size={18} fill="currentColor" />
          )}
        </button>
        <span>
          {time(pos)} <i>/</i> {time(to)}
        </span>
        <input
          aria-label="Seek video"
          type="range"
          min={from}
          max={to}
          step=".01"
          value={pos}
          style={{
            background:
              "linear-gradient(to right,white " +
              pct +
              "%,#ffffff59 " +
              pct +
              "%)",
          }}
          onChange={(e) => seek(+e.target.value)}
        />
        {video.audio && (
          <button
            onClick={() => setMuted(!muted)}
            aria-label={muted ? "Unmute" : "Mute"}
          >
            {muted ? <VolumeX size={19} /> : <Volume2 size={19} />}
          </button>
        )}
        <button
          aria-label={full ? "Close fullscreen" : "Fullscreen"}
          onClick={() =>
            full
              ? document.exitFullscreen()
              : box.current?.requestFullscreen?.()
          }
        >
          {full ? <Minimize size={18} /> : <Maximize size={18} />}
        </button>
      </div>
    </div>
  );
}
