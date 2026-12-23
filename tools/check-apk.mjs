// Verify the developer build with private fixtures, leaving MediaStore untouched.
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { setTimeout as sleep } from "node:timers/promises";
import assert from "node:assert/strict";
const binary = process.env.ADB || ".tools/platform-tools/adb";
const adb = (...args) =>
  execFileSync(binary, args, { encoding: "utf8", timeout: 15000 }).trim();
const app = "com.makeroom.app";
const pid = adb("shell", "pidof", app);
assert.match(pid, /^\d+$/, "Start the test build on one Android device.");
const port = adb(
  "forward",
  "tcp:0",
  "localabstract:webview_devtools_remote_" + pid,
);
let ws;
const temporary = [];
try {
  const targets = await (
    await fetch("http://127.0.0.1:" + port + "/json/list")
  ).json();
  const page = targets.find(
    (t) => t.url === "https://appassets.androidplatform.net/",
  );
  assert(page, "Open the installed test build with --ez test true");
  ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    ws.onopen = resolve;
    ws.onerror = reject;
  });
  let n = 0;
  async function run(expression) {
    const seq = ++n;
    return new Promise((resolve, reject) => {
      const timeout = setTimeout(
        () => reject(Error("No reply from the phone")),
        180000,
      );
      ws.onmessage = (e) => {
        const reply = JSON.parse(e.data);
        if (reply.id !== seq) return;
        clearTimeout(timeout);
        if (reply.error || reply.result.exceptionDetails)
          reject(
            Error(
              reply.error?.message ||
                reply.result.exceptionDetails.exception?.description,
            ),
          );
        else resolve(reply.result.result.value);
      };
      ws.send(
        JSON.stringify({
          id: seq,
          method: "Runtime.evaluate",
          params: { expression, returnByValue: true, awaitPromise: true },
        }),
      );
    });
  }
  await sleep(180);
  assert(
    await run('!!document.querySelector(".guide-page .ask-field")'),
    "Open the video library first",
  );
  for (const [idx, name] of [
    "Aqua Coast",
    "Coast - Ending",
    "Coast - Opening",
  ].entries()) {
    const dest = "cache/sample" + (idx + 1) + ".mp4";
    // Refuse to overwrite files from any other run.
    adb("shell", "run-as", app, "test", "!", "-e", dest);
    temporary.push(dest);
    execFileSync(
      binary,
      ["shell", "-T", "run-as", app, "sh", "-c", "'cat >" + dest + "'"],
      { input: readFileSync("demo/" + name + ".mp4") },
    );
  }
  const result = await run(`new Promise((resolve,reject)=>{
    const old=window.roomResult;
    window.roomResult=(key,ok,r)=>{
       if(key!==-53)return old(key,ok,r)
       window.roomResult=old
       if(ok)resolve(r);else reject(Error(r))
    }
    Room.call(-53,'fixture','{}')
 })`);
  assert.deepEqual(
    result.risk.map((v) => [v.kind, v.start, v.end]),
    [
      ["unique", 5, 7],
      ["audio", 9, 11],
    ],
  );
  assert(result.sizes.length === 2 && result.sizes.every((n) => n > 0));
  console.log("Android matched both gaps and created two playable rescues.");
} finally {
  ws?.close();
  adb("forward", "--remove", "tcp:" + port);
  for (const path of temporary) adb("shell", "run-as", app, "rm", "-f", path);
}
