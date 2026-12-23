/** The video being encoded, and how far the goal is. */
export type Work = {
  id: string;
  index: number;
  count: number;
  found: number;
  goal: number;
  size: number;
  guess: number;
};
declare global {
  interface Window {
    Room?: {
      call: (sequence: number, operation: string, params: string) => void;
      stop: () => void;
      finish?: () => void;
    };
    roomResult?: (sequence: number, ok: boolean, value: unknown) => void;
    roomStatus?: (stage: string, percent: number) => void;
    roomWork?: (detail: Work) => void;
    roomComparison?: (progress: number) => void;
    roomBack?: () => boolean;
  }
}
let seq = 0;
const jobs = new Map<
  number,
  { resolve: (value: unknown) => void; reject: (e: Error) => void }
>();
export const onPhone =
  window.location.origin === "https://appassets.androidplatform.net" &&
  !!window.Room;
if (onPhone)
  window.roomResult = (n, ok, v) => {
    const job = jobs.get(n);
    if (job) {
      jobs.delete(n);
      if (ok) job.resolve(v);
      else job.reject(new Error(String(v)));
    }
  };
export const native = <T>(operation: string, params: unknown = {}) =>
  new Promise<T>((resolve, reject) => {
    if (!onPhone) return reject(new Error("Open the Android app."));
    const n = ++seq;
    jobs.set(n, { resolve: (v) => resolve(v as T), reject });
    window.Room!.call(n, operation, JSON.stringify(params));
  });
