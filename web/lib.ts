import { native, onPhone } from "./device";
export type Option = {
  key: string;
  crf: number;
  size: number;
  quality: number;
  worst: number;
};
export type Video = {
  id: string;
  name: string;
  size: number;
  duration: number;
  width: number;
  height: number;
  codec: string;
  audio: boolean;
  skip_reason: string;
  options: Option[];
  thumb: string | null;
  preview: string;
  overlap: number;
};
export type Job = {
  id: string;
  demo: boolean;
  state: "draft" | "working" | "ready" | "failed";
  step: number;
  phase: string;
  progress: number;
  message: string;
  error: string;
  warnings: string[];
  items: Video[];
};
export type Config = {
  target: number;
  protected: string[];
  remove: string[];
  keep: string[];
};
export type Segment = {
  start: number;
  end: number;
  kind: "unique" | "audio" | "covered" | "shared";
  source: string | null;
  other_start: number | null;
  via?: string;
};
export type Risk = Segment & { id: string; key: string };
export type Review = {
  files: Record<string, Segment[]>;
  risk: Risk[];
  duration: number;
  removedBytes: number;
};
export type Plan = {
  choices: Record<string, number>;
  target: number;
  saved: number;
  maximum: number;
  feasible: boolean;
  total: number;
  output: number;
  rescues: {
    key: string;
    id: string;
    name: string;
    size: number;
    start: number;
    end: number;
  }[];
  entries: {
    name: string;
    key: string;
    size: number;
    type: "smaller" | "original" | "rescue";
  }[];
};
export const fmt = (bytes: number, digits = 1) => {
  const n = Math.abs(bytes);
  const [unit, scale] =
    n >= 1e9
      ? (["GB", 1e9] as const)
      : n >= 1e6 || n === 0
        ? (["MB", 1e6] as const)
        : n >= 1000
          ? (["KB", 1000] as const)
          : (["B", 1] as const);
  return Number((bytes / scale).toFixed(digits)) + " " + unit;
};
export function time(sec: number, fine = false) {
  const n = Math.max(0, Math.round(sec * (fine ? 100 : 1)) / (fine ? 100 : 1));
  return (
    Math.floor(n / 60) +
    ":" +
    String(Math.floor(n % 60)).padStart(2, "0") +
    (fine && n % 1
      ? "." + String(Math.round((n % 1) * 100)).padStart(2, "0")
      : "")
  );
}
export const sec = (n: number) => Number(n.toFixed(2)) + "s";
export const title = (v: Video) => v.name.replace(/\.[^.]+$/, "");
export const count = (n: number, noun: string) =>
  n + " " + noun + (n === 1 ? "" : "s");
export const toggle = (ids: string[], id: string) =>
  ids.includes(id) ? ids.filter((i) => i !== id) : [...ids, id];
export const base = (job: Job) => "/api/jobs/" + job.id;
export const media = (job: Job, key: string) => base(job) + "/media/" + key;
export const sum = (items: Video[]) => items.reduce((s, v) => s + v.size, 0);
export function initial(job: Job): Config {
  const bytes = sum(job.items);
  const possible = job.items.reduce(
    (s, v) => s + v.size - Math.min(...v.options.map((o) => o.size)),
    0,
  );
  const unit = bytes > 1e7 ? 1e6 : bytes > 1e6 ? 1e5 : 1000;
  return {
    target: Math.min(possible, Math.round((bytes * 0.3) / unit) * unit),
    protected: [],
    remove: [],
    keep: [],
  };
}
export async function request<T>(
  url: string,
  data?: unknown,
  method = data === undefined ? "GET" : "POST",
): Promise<T> {
  if (onPhone && url.startsWith("/api/jobs/device/"))
    return native<T>(url.split("/").pop()!, data);
  const res = await fetch(url, {
    method,
    headers: { "X-Make-Room": "1", "Content-Type": "application/json" },
    body: data === undefined ? undefined : JSON.stringify(data),
  });
  if (!res.ok) {
    let info = await res.json().catch(() => null);
    throw new Error(
      typeof info?.detail === "string"
        ? info.detail
        : "Unable to complete this request. Check the local server.",
    );
  }
  return res.json();
}
export function upload(
  job: Job,
  file: File,
  progress: (n: number) => void,
  signal: AbortSignal,
) {
  return new Promise<void>((resolve, reject) => {
    const req = new XMLHttpRequest();
    req.open(
      "PUT",
      base(job) + "/upload?name=" + encodeURIComponent(file.name),
    );
    req.setRequestHeader("X-Make-Room", "1");
    req.upload.onprogress = (e) => progress(e.loaded);
    req.onerror = () =>
      reject(
        new Error(
          "Cannot reach this computer. Check the connection and retry.",
        ),
      );
    req.onabort = () => reject(new DOMException("Cancelled", "AbortError"));
    req.onload = () => {
      if (req.status === 200) resolve();
      else {
        try {
          reject(new Error(JSON.parse(req.responseText).detail));
        } catch {
          reject(new Error("Unable to read this video."));
        }
      }
    };
    const cancel = () => req.abort();
    signal.throwIfAborted();
    signal.addEventListener("abort", cancel, { once: true });
    req.onloadend = () => signal.removeEventListener("abort", cancel);
    req.send(file);
  });
}
