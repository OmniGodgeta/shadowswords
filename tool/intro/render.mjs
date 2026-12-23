// node render.mjs [intro.html|intro-pixel.html]  (needs logo.webp + frames/ in cwd)
import fs from "node:fs";
const PW="/home/shadowswords/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright-core";
const { chromium } = await import(`${PW}/index.mjs`);
const b = await chromium.launch({ executablePath: "/usr/bin/chromium", headless: true, args: ["--allow-file-access-from-files"] });
const p = await b.newPage({ viewport: { width: 1080, height: 1920 } });
const page = process.argv[2] || "intro.html";
await p.goto("file://" + process.cwd() + "/" + page); await p.evaluate(() => window.ready);
const FPS = 60, N = Math.round(3.5 * FPS);
for (let i = 0; i < N; i++) {
  const d = await p.evaluate((t) => draw(t), i / FPS);
  fs.writeFileSync(`frames/f${String(i).padStart(4, "0")}.png`, Buffer.from(d.split(",")[1], "base64"));
}
await b.close(); console.log("frames", N);
