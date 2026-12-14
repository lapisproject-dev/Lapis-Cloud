// Run after `pnpm build`:  node --test test/*.test.mjs
// Checks the built template (build/) and, when a Chrome binary is available, the layout geometry of the
// speaker and grid layouts in a 1280x720 viewport. No LiveKit server is involved: the DOM is a static
// fixture shaped like what SpeakerLayout / GridLayout render.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const assets = join(root, 'build', 'assets');
assert.ok(existsSync(join(root, 'build', 'index.html')), 'build/ is missing: run `pnpm build` first');
const files = readdirSync(assets);
const cssFile = files.find((f) => f.endsWith('.css'));
const jsFile = files.find((f) => f.endsWith('.js'));
const css = readFileSync(join(assets, cssFile), 'utf8');
const js = readFileSync(join(assets, jsFile), 'utf8');

test('index.html loads a module script', () => {
  const html = readFileSync(join(root, 'build', 'index.html'), 'utf8');
  assert.match(html, /<script type="module"[^>]*src="[^"]*\.js"/);
});

test('bundle contains the egress SDK start/end signals and livekit-client', () => {
  assert.ok(js.includes('START_RECORDING'), 'START_RECORDING literal missing');
  assert.ok(js.includes('END_RECORDING'), 'END_RECORDING literal missing');
  assert.ok(/livekit-client|RoomEvent|ConnectionState/.test(js));
});

test('CSS carries the Lapis override selectors, all prefixed', () => {
  assert.ok(css.includes('.roomContainer .lk-focus-layout'));
  assert.ok(!/@import|url\(\s*["']?https?:/.test(css), 'no external imports or urls');
});

function findChrome() {
  const candidates = [process.env.CHROME_BIN, 'google-chrome-stable', 'google-chrome', 'chromium', 'chromium-browser'];
  for (const c of candidates.filter(Boolean)) {
    try {
      execFileSync(c, ['--version'], { stdio: 'ignore' });
      return c;
    } catch {
      /* try next */
    }
  }
  return null;
}
const chrome = findChrome();
const skip = chrome ? false : 'no Chrome binary found (set CHROME_BIN): geometry NOT verified';
if (skip) console.warn('SKIPPED geometry tests:', skip);

const tile = (extra = '') =>
  `<div class="lk-participant-tile" ${extra}><video class="lk-participant-media-video" data-lk-orientation="landscape" data-lk-source="camera"></video></div>`;

function measure(body, cssText, probe) {
  const dir = mkdtempSync(join(tmpdir(), 'egress-tpl-'));
  writeFileSync(join(dir, 's.css'), cssText);
  const page = `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="s.css"></head>
<body><div class="container"><div class="lk-room-container" data-lk-theme="default">${body}</div></div>
<pre id="r"></pre><script>
const out = {};
${probe}
document.getElementById('r').textContent = JSON.stringify(out);
</script></body></html>`;
  writeFileSync(join(dir, 'p.html'), page);
  const dom = execFileSync(
    chrome,
    ['--headless=new', '--no-sandbox', '--disable-gpu', '--window-size=1280,720', '--virtual-time-budget=1500', '--dump-dom', `file://${join(dir, 'p.html')}`],
    { encoding: 'utf8', timeout: 60000 },
  );
  const m = dom.match(/<pre id="r">([\s\S]*?)<\/pre>/);
  assert.ok(m, 'probe output missing');
  return JSON.parse(m[1].replace(/&quot;/g, '"').replace(/&amp;/g, '&'));
}

const rect = (sel) =>
  `{const e=document.querySelector('${sel}');const r=e.getBoundingClientRect();out['${sel}']={x:r.x,y:r.y,w:r.width,h:r.height,fit:getComputedStyle(e).objectFit};}`;

const speaker = `<div class="roomContainer"><div class="lk-focus-layout"><div class="lk-carousel" data-lk-orientation="vertical">${tile()}${tile()}</div>${tile()}</div></div>`;
const speakerProbe =
  `{const t=document.querySelector('.lk-focus-layout > .lk-participant-tile');const r=t.getBoundingClientRect();` +
  `const v=t.querySelector('video').getBoundingClientRect();const f=document.querySelector('.lk-focus-layout').getBoundingClientRect();` +
  `out.tile={x:r.x,y:r.y,w:r.width,h:r.height};out.video={w:v.width,h:v.height};out.layout={y:f.y,h:f.height};` +
  `out.fit=getComputedStyle(t.querySelector('video')).objectFit;}`;

test('speaker: focus tile is 16:9, centred, inside the layout, picture not cropped', { skip }, () => {
  const o = measure(speaker, css, speakerProbe);
  assert.equal(o.fit, 'contain');
  assert.ok(Math.abs(o.tile.w / o.tile.h - 16 / 9) < 0.01, `tile ratio ${o.tile.w / o.tile.h}`);
  assert.ok(Math.abs(o.video.w - o.tile.w) < 1 && Math.abs(o.video.h - o.tile.h) < 1, 'video fills the tile');
  assert.ok(o.tile.y >= o.layout.y && o.tile.y + o.tile.h <= o.layout.y + o.layout.h + 0.5, 'tile inside layout');
  const top = o.tile.y - o.layout.y;
  const bottom = o.layout.y + o.layout.h - (o.tile.y + o.tile.h);
  assert.ok(Math.abs(top - bottom) < 2, `vertically centred (top ${top}, bottom ${bottom})`);
});

test('speaker without overrides is cropped (control: object-fit is cover without the override)', { skip }, () => {
  const stock = css.replace(/[^{}]*\.roomContainer \.lk-focus-layout[^{}]*\{[^}]*\}/g, '');
  const o = measure(speaker, stock, speakerProbe);
  assert.equal(o.fit, 'cover');
});

test('grid layout geometry is identical with and without the overrides', { skip }, () => {
  const grid = `<div class="roomContainer"><div class="lk-grid-layout-wrapper"><div class="lk-grid-layout" data-lk-user-count="4">${tile()}${tile()}${tile()}${tile()}</div></div></div>`;
  const probe = `out.boxes=[...document.querySelectorAll('.lk-grid-layout .lk-participant-tile')].map(e=>{const r=e.getBoundingClientRect();return [r.x,r.y,r.width,r.height];});out.fit=getComputedStyle(document.querySelector('video')).objectFit;`;
  const stock = css.replace(/[^{}]*\.roomContainer \.lk-focus-layout[^{}]*\{[^}]*\}/g, '');
  const a = measure(grid, css, probe);
  const b = measure(grid, stock, probe);
  assert.equal(a.boxes.length, 4);
  assert.deepEqual(a, b);
});
