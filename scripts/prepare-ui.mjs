// Usage: node prepare-ui.mjs <source image dir> <output dir>
// Copies the images as content-hashed files and writes manifest.json for the app.
import { createHash } from "node:crypto";
import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { extname, join } from "node:path";

const [src, out] = process.argv.slice(2);
mkdirSync(out, { recursive: true });

const allowed = new Set([".jpg", ".jpeg", ".png", ".webp"]);
const files = [];
if (existsSync(src)) {
  const names = readdirSync(src)
    .filter((n) => allowed.has(extname(n).toLowerCase()))
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
  for (const name of names) {
    const hash = createHash("sha256").update(readFileSync(join(src, name))).digest("hex").slice(0, 12);
    const ext = extname(name).toLowerCase() === ".jpeg" ? ".jpg" : extname(name).toLowerCase();
    const target = `${hash}${ext}`;
    copyFileSync(join(src, name), join(out, target));
    if (!files.includes(target)) files.push(target);
  }
}
writeFileSync(join(out, "manifest.json"), JSON.stringify({ files }));
console.log(`    prepared ${files.length} image(s) for the app`);
