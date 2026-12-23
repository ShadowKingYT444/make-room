// Run against a local Make Room server. The downloads stay in Playwright's temp directory.
import { chromium } from "playwright-core";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
const root = process.env.MAKEROOM_URL ?? "http://127.0.0.1:8765";
const browser = await chromium.launch({ channel: "chrome", headless: true });
try {
  const errors = [];
  async function open(mobile) {
    const p = await browser.newPage({
      viewport: mobile
        ? { width: 390, height: 850 }
        : { width: 1366, height: 900 },
      isMobile: mobile,
      hasTouch: mobile,
      acceptDownloads: true,
    });
    p.setDefaultTimeout(12000);
    p.on("pageerror", (e) => errors.push(e.message));
    p.on("response", (r) => {
      if (r.status() >= 400) errors.push(r.url() + " " + r.status());
    });
    await p.goto(root);
    await p.locator(".ask-field").waitFor({ timeout: 120000 });
    await fit(p);
    assert.equal(await p.locator(".video-row").count(), 0);
    const input = p.getByLabel("Storage request");
    await input.fill("Delete everything");
    await input.press("Enter");
    await p.getByRole("alert").waitFor();
    await input.fill("Free up 5 MB");
    await input.press("Enter");
    await p.locator(".plan-answer").waitFor();
    await fit(p);
    assert.match(await p.locator(".answer-label").innerText(), /Ready to save/);
    await by(p, "Start over").click();
    await p.locator(".guide-foot").click();
    await p.waitForSelector(".video-row", { timeout: 120000 });
    await p.waitForFunction(
      () =>
        document.querySelectorAll(".player video").length === 2 &&
        [...document.querySelectorAll(".player video")].every(
          (v) => v.readyState >= 2 && v.currentTime > 1,
        ),
    );
    return p;
  }
  const by = (p, name) => p.getByRole("button", { name, exact: true });
  const fit = async (p) =>
    assert(
      await p.evaluate(
        () => document.documentElement.scrollWidth <= window.innerWidth,
      ),
      "Page overflows",
    );
  const page = await open(false);
  await fit(page);
  await by(page, "Play").click();
  await page.waitForFunction(() =>
    [...document.querySelectorAll("video")].every(
      (v) => v.currentTime > 2.45 && !v.paused,
    ),
  );
  await by(page, "Pause").click();
  const t = await page
    .locator("video")
    .evaluateAll((v) => v.map((x) => x.currentTime));
  assert(Math.abs(t[0] - t[1]) < 0.15, "Video comparison drift");
  await page.getByLabel("Compare original and optimized").press("ArrowRight");
  assert.match(await page.locator(".grip").getAttribute("style"), /51%/);
  await page.getByLabel("Target in MB").fill("5");
  await page.getByLabel("Target in MB").press("Enter");
  await page.waitForFunction(
    () =>
      document.querySelectorAll(".video-row small").length === 5 &&
      [...document.querySelectorAll(".video-row small")].filter(
        (e) => e.innerText === "Optimized",
      ).length === 1,
  );
  await by(page, "Reset plan").click();
  await by(page, "Review changes").click();
  await page.waitForFunction(() =>
    document.querySelector(".reel-actions")?.innerText.includes("2 /"),
  );
  await by(page, "Close review").click();
  await by(page, "Protect Aqua Coast").click();
  await by(page, "Export videos").waitFor();
  await page.waitForFunction(() =>
    document.querySelector(".result strong")?.textContent?.startsWith("Save"),
  );
  assert(
    await page.locator(".video-row").first().getByText("Protected").isVisible(),
  );
  await by(page, "Reset plan").click();
  await by(page, "Last Copy").click();
  await page.getByText("4s at risk").waitFor();
  await page.getByRole("checkbox", { name: /Coast - Opening/ }).check();
  await page.getByText("9s at risk").waitFor();
  await page.getByRole("checkbox", { name: /Coast - Opening/ }).uncheck();
  await page.getByText("4s at risk").waitFor();
  await by(page, "Play loss reel").click();
  await page.getByText("Sound at risk", { exact: true }).first().waitFor();
  await page.waitForFunction(
    () =>
      document
        .querySelector(".captions")
        ?.innerText.includes("Sound at risk") &&
      document.querySelector("video").currentTime > 9.15,
  );
  assert.equal(
    await page.locator(".player video").evaluate((v) => v.muted),
    false,
  );
  await by(page, "Compare Coast - Ending").click();
  await page.getByText("Matching copy").waitFor();
  await page.waitForFunction(
    () => Math.abs(document.querySelector("video").currentTime - 2) < 0.05,
  );
  await by(page, "Rescue 2 moments & apply").click();
  await by(page, "Export videos").click();
  assert.equal(await page.locator(".filelist a").count(), 6);
  const pending = page.waitForEvent("download");
  await by(page, "Download ZIP to this device").click();
  const zip = await pending;
  assert.equal(zip.suggestedFilename(), "Make Room.zip");
  const bytes = (await fs.stat(await zip.path())).size;
  assert(bytes > 19_000_000 && bytes < 21_010_000);
  console.log("Desktop passed. Rescue ZIP", bytes, "bytes");
  await page.reload();
  await page.locator(".guide-foot").click();
  await page.getByText(/2 moments rescued/).waitFor();
  await page.close();
  const mobile = await open(true);
  for (const width of [320, 360, 412, 768, 850, 900, 1024, 390]) {
    await mobile.setViewportSize({ width, height: 840 });
    await fit(mobile);
  }
  // The physical Samsung reported 756 × 298 with the browser bars visible.
  for (const [width, height] of [
    [756, 298],
    [667, 322],
    [920, 390],
  ]) {
    await mobile.setViewportSize({ width, height });
    await fit(mobile);
    const frame = await mobile.locator(".preview").boundingBox();
    const summary = await mobile.locator(".target").boundingBox();
    assert(
      frame.height <= height,
      "The comparison and transport controls should fit together.",
    );
    assert(
      summary.x > frame.x + frame.width,
      "Keep the target next to the preview in landscape.",
    );
  }
  await by(mobile, "Last Copy").tap();
  await mobile.getByText("4s at risk").waitFor();
  await mobile.setViewportSize({ width: 756, height: 298 });
  await fit(mobile);
  assert((await mobile.locator(".player").boundingBox()).height <= 298);
  await mobile.setViewportSize({ width: 384, height: 651 });
  await mobile.getByText("4s at risk").waitFor();
  await fit(mobile);
  await mobile
    .getByRole("checkbox", { name: /Rescue Aqua Coast at 0:09/ })
    .uncheck();
  await by(mobile, "Rescue 1 moment & apply").tap();
  await by(mobile, "Apply without 1 moment").tap();
  await mobile.getByText("1 unmatched moment excluded.").waitFor();
  await by(mobile, "Import videos").tap();
  await mobile
    .locator("input[type=file]")
    .setInputFiles(["demo/Coast - Opening.mp4", "demo/Coast - Ending.mp4"]);
  await mobile.locator(".plan-answer .secondary").click({ timeout: 90000 });
  await mobile
    .getByText("Close library & clear working files")
    .waitFor({ timeout: 90000 });
  await fit(mobile);
  assert.equal(await mobile.locator(".video-row").count(), 2);
  await mobile.getByText("Close library & clear working files").click();
  await mobile.locator(".guide-foot").click();
  await mobile.getByText("Sample library").waitFor();
  assert.equal(await mobile.locator(".video-row").count(), 5);
  assert.deepEqual(errors, []);
  console.log(
    "Mobile layout, touch selection, import, encode, cleanup passed.",
  );
} finally {
  await browser.close();
}
