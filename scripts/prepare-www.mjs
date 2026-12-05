// Builds the app's web folder (www) from the SteadyCent website repository,
// so the phone apps always use the same app code as steadycent.net/app.
// Usage: node scripts/prepare-www.mjs <path to steadycent repo> <output folder>
import fs from 'node:fs';
import path from 'node:path';

const [site, out] = process.argv.slice(2);
if (!site || !out) throw new Error('usage: prepare-www.mjs <site> <out>');
fs.rmSync(out, { recursive: true, force: true });
fs.mkdirSync(out, { recursive: true });

let html = fs.readFileSync(path.join(site, 'app/index.html'), 'utf8');
const swap = (from, to) => {
  if (!html.includes(from)) throw new Error('expected text not found: ' + from);
  html = html.split(from).join(to);
};
// On the website the app lives in /app/ beside the icons and reader; in the phone app everything sits together.
swap('href="../apple-touch-icon.png"', 'href="apple-touch-icon.png"');
swap("new URL('../ocr/',location.href)", "new URL('ocr/',location.href)");
html = html.replace(/<link rel="manifest"[^>]*>\n?/, ''); // the web-app manifest isn't used inside the phone apps
fs.writeFileSync(path.join(out, 'index.html'), html);

for (const f of ['apple-touch-icon.png', 'icon-192.png', 'icon-512.png']) {
  fs.copyFileSync(path.join(site, f), path.join(out, f));
}
fs.cpSync(path.join(site, 'ocr'), path.join(out, 'ocr'), { recursive: true });
console.log('www ready:', fs.readdirSync(out).join(', '));
