import { chromium } from "playwright-core";
const browser = await chromium.launch({ channel: "chrome", headless: true });
const page = await browser.newPage({ viewport: { width: 1440, height: 1020 } });
page.on("pageerror", (error) => console.log("Error", error.message));
page.on("console", (msg) => {
  if (msg.type() === "error") console.log("Console", msg.text());
});
await page.goto("http://127.0.0.1:8765/");
for (const [name, w, h] of [
  ["desk", 1440, 1020],
  ["mob", 390, 854],
  ["mini", 330, 780],
]) {
  await page.setViewportSize({ width: w, height: h });
  await page.waitForTimeout(550);
  await page.screenshot({
    path: "/tmp/room-" + name + ".jpg",
    fullPage: true,
    quality: 86,
  });
}
await page.getByRole("button", { name: "Last Copy", exact: true }).click();
for (const [name, w, h] of [
  ["lost", 1440, 1020],
  ["lostmob", 390, 854],
]) {
  await page.setViewportSize({ width: w, height: h });
  await page.waitForTimeout(550);
  await page.screenshot({
    path: "/tmp/room-" + name + ".jpg",
    fullPage: true,
    quality: 86,
  });
}
await browser.close();
