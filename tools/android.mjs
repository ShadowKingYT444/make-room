// Physical Chrome smoke test. Restrict CDP input to a fresh Make Room tab.
// The test uses the bundled media exclusively, with no gallery access.
import { execFileSync } from "node:child_process";
import { existsSync } from "node:fs";
import { writeFile } from "node:fs/promises";
import { setTimeout as sleep } from "node:timers/promises";
import { randomUUID } from "node:crypto";
import assert from "node:assert/strict";

const binary =
  process.env.ADB ||
  (existsSync(".tools/platform-tools/adb")
    ? ".tools/platform-tools/adb"
    : "adb");
const adb = (...args) =>
  execFileSync(binary, args, { encoding: "utf8", timeout: 12000 }).trim();
const port = Number(process.env.PORT ?? 8765);
const root = "http://127.0.0.1:" + port;
const url = root + "/?android-test=" + randomUUID();
const endpoint = await fetch(root + "/api/demo");
assert(endpoint.ok, "Start ./run before testing");
assert.equal(adb("get-state"), "device", "Authorize one connected Android");
console.log(
  "Device",
  adb("shell", "getprop", "ro.product.model"),
  "Android",
  adb("shell", "getprop", "ro.build.version.release"),
);
const mappings = adb("reverse", "--list")
  .split("\n")
  .map((line) => line.trim().split(/\s+/));
const bound = mappings.find((m) => m[1] === "tcp:" + port);
if (bound)
  assert.equal(
    bound[2],
    "tcp:" + port,
    "This port already has a different reverse mapping.",
  );
else adb("reverse", "--no-rebind", "tcp:" + port, "tcp:" + port);
const forward = adb("forward", "tcp:0", "localabstract:chrome_devtools_remote");
const dev = "http://127.0.0.1:" + forward;
let socket;
const seen = [];
async function until(fn, label, timeout = 12000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    const result = await fn();
    if (result) return result;
    await sleep(120);
  }
  throw new Error("Timeout waiting for " + label);
}
async function attach() {
  const out = adb(
    "shell",
    "am",
    "start",
    "-a",
    "android.intent.action.VIEW",
    "-d",
    url,
    "com.android.chrome",
  );
  if (out.includes("Error:")) throw Error("Could not launch Android Chrome");
  const address = await until(
    async () => {
      try {
        const targets = await (
          await fetch(dev + "/json/list", { signal: AbortSignal.timeout(2000) })
        ).json();
        return targets.find((t) => t.type === "page" && t.url === url)
          ?.webSocketDebuggerUrl;
      } catch {
        return null;
      }
    },
    "the Make Room test tab in Android Chrome",
    18000,
  );
  socket = new WebSocket(address);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = reject;
  });
  let id = 0;
  const pending = new Map();
  socket.onmessage = ({ data }) => {
    const m = JSON.parse(data);
    if (m.method === "Runtime.exceptionThrown")
      seen.push(m.params.exceptionDetails.text);
    if (!pending.has(m.id)) return;
    const cb = pending.get(m.id);
    pending.delete(m.id);
    if (m.error) cb.reject(Error(m.error.message));
    else cb.resolve(m.result);
  };
  const command = (method, params = {}) =>
    new Promise((resolve, reject) => {
      const seq = ++id;
      const timer = setTimeout(() => {
        pending.delete(seq);
        reject(Error("No reply for " + method));
      }, 30000);
      pending.set(seq, {
        resolve: (result) => {
          clearTimeout(timer);
          resolve(result);
        },
        reject: (e) => {
          clearTimeout(timer);
          reject(e);
        },
      });
      socket.send(JSON.stringify({ id: seq, method, params }));
    });
  await command("Runtime.enable");
  const run = async (expr) => {
    const r = await command("Runtime.evaluate", {
      expression:
        "location.href===" +
        JSON.stringify(url) +
        "? (async()=>{return (" +
        expr +
        ')})() : Promise.reject(Error("Test tab changed"))',
      awaitPromise: true,
      returnByValue: true,
    });
    if (r.exceptionDetails)
      throw new Error(
        r.exceptionDetails.exception?.description || r.exceptionDetails.text,
      );
    return r.result?.value;
  };
  const wait = (condition, name, ms) => until(() => run(condition), name, ms);
  const get = (selector) =>
    "document.querySelector(" + JSON.stringify(selector) + ")";
  const ready = (sel) => wait("!!" + get(sel), sel);
  const touch = (type, point) =>
    command("Input.dispatchTouchEvent", {
      type,
      touchPoints: point ? [point] : [],
    });
  async function point(sel, fraction = 0.5) {
    const el = get(sel);
    await wait(el + " && !" + el + ".disabled", sel + " enabled");
    await run(el + '.scrollIntoView({block:"center",behavior:"instant"})');
    await sleep(180);
    return run(
      "(()=>{const e=" +
        el +
        ",r=e.getBoundingClientRect(),x=r.x+r.width*" +
        fraction +
        ',y=r.y+r.height/2;if(!e.contains(document.elementFromPoint(x,y)))throw Error("Target is obscured: "+e.tagName);return {x,y,w:r.width}})()',
    );
  }
  const tap = async (sel, fraction) => {
    const { x, y } = await point(sel, fraction);
    await touch("touchStart", { x, y });
    await sleep(55);
    await touch("touchEnd");
    await sleep(190);
  };
  async function drag(sel, from, to) {
    const { x, y, w } = await point(sel, from);
    await touch("touchStart", { x, y });
    for (let i = 1; i <= 8; i++) {
      await touch("touchMove", { x: x + ((to - from) * w * i) / 8, y });
      await sleep(32);
    }
    await touch("touchEnd");
    await sleep(300);
  }
  async function screenshot(name) {
    if (!process.env.MAKEROOM_SHOTS) return;
    assert(await run('!!document.querySelector(".sample,.last-layout")'));
    const { data } = await command("Page.captureScreenshot", {
      format: "jpeg",
      quality: 82,
    });
    await writeFile(
      process.env.MAKEROOM_SHOTS + "/" + name + ".jpg",
      Buffer.from(data, "base64"),
    );
  }
  return { run, wait, ready, tap, drag, screenshot };
}
try {
  const { run, wait, ready, tap, drag, screenshot } = await attach();
  const q = (s) => "document.querySelector(" + JSON.stringify(s) + ")";
  const text = (s) => q(s) + "?.innerText";
  const videos = '[...document.querySelectorAll(".player video")]';
  const fit = async () =>
    assert(
      await run("document.documentElement.scrollWidth<=innerWidth"),
      "Horizontal overflow",
    );
  await ready(".guide-foot");
  await tap(".guide-foot");
  await wait("!!" + q(".sample"), "bundled videos", 90000);
  await fit();
  console.log(
    "Page opened",
    await run(
      "({width:innerWidth,height:innerHeight,dpr:devicePixelRatio,visible:document.visibilityState,savings:" +
        text(".result strong") +
        "})",
    ),
  );
  await wait(
    videos +
      ".length===2&&" +
      videos +
      ".every(v=>v.readyState>=2&&v.currentTime>1)",
    "first pair of video frames",
  );
  await screenshot("plan");
  assert(
    await run(
      'document.querySelector(".player").getBoundingClientRect().height <= innerHeight',
    ),
    "Preview taller than the screen",
  );
  await run(
    'document.querySelector(".preview").scrollIntoView({block:"center"})',
  );
  await sleep(300);
  await screenshot("comparison");
  await drag(".split", 0.5, 0.73);
  const split = await run(q(".split") + ".valueAsNumber");
  assert(split > 64, "Divider drag failed");
  await tap('.controls [aria-label="Play"]');
  await wait(
    videos + ".every(v=>v.currentTime>2.6&&!v.paused)",
    "synchronized playback",
  );
  await tap('.controls [aria-label="Pause"]');
  const times = await run(videos + ".map(v=>v.currentTime)");
  console.log("Split", split, "Playback", times);
  assert(Math.abs(times[0] - times[1]) < 0.2);
  await drag(".budget", 0.33, 0.19);
  console.log("Slider target", await run(q(".targetnum input") + ".value"));
  assert.notEqual(await run(q(".targetnum input") + ".value"), "9");
  await tap(".reset");
  await tap(".review-button");
  await wait(
    text(".reel-actions") + '?.includes("2 /")',
    "second comparison in reel",
  );
  await tap('[aria-label="Close review"]');
  await tap('[aria-label="Protect Aqua Coast"]');
  await ready(".shift");
  console.log("Protected", await run(text(".shift")));
  await tap(".reset");
  await tap("nav button:nth-child(2)");
  await wait(text(".reel-top h2") + '==="4s at risk"', "loss preview");
  await fit();
  await screenshot("last-copy");
  await tap(".file-option:nth-child(3) input");
  await wait(text(".reel-top h2") + '==="9s at risk"', "combined exclusion");
  await tap(".file-option:nth-child(3) input");
  await wait(
    text(".reel-top h2") + '==="4s at risk"',
    "restore supporting clip",
  );
  await tap(".reel-top button");
  await wait(
    text(".captions") +
      '?.includes("Footage at risk") && document.querySelector("video").currentTime>5.05',
    "first loss",
  );
  await wait(
    text(".captions") +
      '?.includes("Sound at risk") && document.querySelector("video").currentTime>9.12',
    "audio loss",
  );
  console.log(
    "Audio gap",
    await run(
      '({time:document.querySelector("video").currentTime,muted:document.querySelector("video").muted})',
    ),
  );
  await screenshot("audio");
  await tap(".focus-caption button");
  await wait(
    text(".captions") +
      '?.includes("Matching copy") && Math.abs(document.querySelector("video").currentTime-2)<.1',
    "matching excerpt",
  );
  await tap(".rescue .primary");
  await ready(".rescue-cost");
  await tap(".actions .primary");
  await wait(
    'document.querySelectorAll(".filelist a").length===6',
    "six files in export",
  );
  console.log("Rescue", await run(text(".dialog-body p")));
  // Read the real archive on this phone without adding files to Downloads.
  const receipt = await run(`(async()=>{
   const selection=JSON.parse(sessionStorage.getItem('make-room.session.v1'))
   const base='/api/jobs/'+selection.id
   const params={method:'POST',headers:{'x-make-room':'1','content-type':'application/json'},body:JSON.stringify(selection.config)}
   const {key}=await (await fetch(base+'/export',params)).json()
   const archive=await (await fetch(base+'/media/'+key)).arrayBuffer()
   const head=new DataView(archive)
   return {size:archive.byteLength,header:head.getUint32(0,true),entries:head.getUint16(archive.byteLength-12,true)}
 })()`);
  assert.equal(receipt.header, 0x04034b50);
  assert.equal(receipt.entries, 7);
  console.log("Android received ZIP with six videos and credits", receipt.size);
  await tap("dialog .icon");
  await tap(".reset");
  await wait('!document.querySelector(".rescue-cost")', "plan reset");
  // Feed the real file input with copies of the sample videos in browser memory.
  await tap(".header-end button");
  await ready("dialog .dropzone");
  const bytes = await run(`(async()=>{
   const library=await (await fetch('/api/demo')).json()
   const dt=new DataTransfer()
   let bytes=0
   for(const item of library.items.slice(0,3)){
     const response=await fetch('/api/jobs/'+library.id+'/media/'+item.id)
     const blob=await response.blob()
     bytes+=blob.size
     dt.items.add(new File([blob],item.name,{type:'video/mp4'}))
   }
   const field=document.querySelector('input[type=file]')
   field.files=dt.files
   field.dispatchEvent(new Event('change',{bubbles:true}))
   return bytes
 })()`);
  console.log("Importing three test files over USB", bytes);
  await wait(
    '!!document.querySelector(".plan-answer .secondary")',
    "import result",
    90000,
  );
  await tap(".plan-answer .secondary");
  await wait(
    '!document.querySelector(".sample") && document.querySelectorAll(".video-row").length===3',
    "three imported files",
    90000,
  );
  await fit();
  await tap("nav button:nth-child(2)");
  await tap(".file-option:first-child input");
  await wait(
    text(".reel-top h2") + '==="4s at risk"',
    "gap detection after upload",
  );
  await tap("nav button:first-child");
  await tap("footer .link");
  await ready(".guide-foot");
  await tap(".guide-foot");
  await wait('!!document.querySelector(".sample")', "clear test session");
  console.log("Fresh upload, processing, gap detection and cleanup passed.");
  await run("window.scrollTo(0,0)");
  assert.deepEqual(seen, []);
  console.log("Android touch and playback tests passed.");
} finally {
  socket?.close();
  adb("forward", "--remove", "tcp:" + forward);
}
