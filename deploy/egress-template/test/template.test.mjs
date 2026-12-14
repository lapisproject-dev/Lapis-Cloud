// Run after `pnpm build`:  node --test test/*.test.mjs
// Checks the built template (build/) and, when a Chrome binary is available, the layout geometry of the
// speaker and grid layouts at 1920x1080 and 1280x720. No LiveKit server is involved: the DOM is a static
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

function measure(body, cssText, probe, size = [1920, 1080]) {
  const dir = mkdtempSync(join(tmpdir(), 'egress-tpl-'));
  writeFileSync(join(dir, 's.css'), cssText);
  const page = `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="s.css"></head>
<body style="margin:0"><div class="container"><div class="lk-room-container" data-lk-theme="default">${body}</div></div>
<pre id="r"></pre><script>
const out = {};
${probe}
document.getElementById('r').textContent = JSON.stringify(out);
</script></body></html>`;
  writeFileSync(join(dir, 'p.html'), page);
  const dom = execFileSync(
    chrome,
    ['--headless=new', '--no-sandbox', '--disable-gpu', `--window-size=${size[0]},${size[1]}`, '--virtual-time-budget=1500', '--dump-dom', `file://${join(dir, 'p.html')}`],
    { encoding: 'utf8', timeout: 60000 },
  );
  const m = dom.match(/<pre id="r">([\s\S]*?)<\/pre>/);
  assert.ok(m, 'probe output missing');
  return JSON.parse(m[1].replace(/&quot;/g, '"').replace(/&amp;/g, '&'));
}

const rect = (sel) =>
  `{const e=document.querySelector('${sel}');const r=e.getBoundingClientRect();out['${sel}']={x:r.x,y:r.y,w:r.width,h:r.height,fit:getComputedStyle(e).objectFit};}`;

const speakerN = (n) =>
  `<div class="roomContainer"><div class="lk-focus-layout"><div class="lk-carousel" data-lk-orientation="vertical">${Array.from({ length: n }, () => tile()).join('')}</div>${tile()}</div></div>`;
const speaker = speakerN(2);
const speakerProbe =
  `{const t=document.querySelector('.lk-focus-layout > .lk-participant-tile');const r=t.getBoundingClientRect();` +
  `const v=t.querySelector('video');const f=document.querySelector('.lk-focus-layout').getBoundingClientRect();` +
  `const c=document.querySelector('.lk-carousel');out.vp={w:innerWidth,h:innerHeight};c.style.pointerEvents='auto';` +
  `out.tile={x:r.x,y:r.y,w:r.width,h:r.height};out.layout={x:f.x,y:f.y,w:f.width,h:f.height};` +
  `out.fit=getComputedStyle(v).objectFit;out.radius=getComputedStyle(t).borderRadius;` +
  `out.carousel={sh:c.scrollHeight,ch:c.clientHeight,overflow:getComputedStyle(c).overflowY};` +
  `out.small=[...c.children].map(e=>{const b=e.getBoundingClientRect();const hit=document.elementFromPoint(b.x+b.width/2,b.y+b.height/2);` +
  `return {x:b.x,y:b.y,w:b.width,h:b.height,vis:getComputedStyle(e).visibility,hit:!!hit&&e.contains(hit)};});}`;

const SIZES = [
  [1920, 1080],
  [1280, 720],
];
const inside = (b, f) => b.x >= f.x - 1 && b.y >= f.y - 1 && b.x + b.w <= f.x + f.w + 1 && b.y + b.h <= f.y + f.h + 1;
const overlap = (a, b) => a.x < b.x + b.w - 1 && b.x < a.x + a.w - 1 && a.y < b.y + b.h - 1 && b.y < a.y + a.h - 1;

for (const size of SIZES) {
  const [W, H] = size;
  const tag = `${W}x${H}`;

  test(`speaker ${tag}: focus tile fills the frame, picture contained, no radius`, { skip }, () => {
    const o = measure(speaker, css, speakerProbe, size);
    const f = o.layout;
    // headless Chrome may reserve some height for window chrome: compare with the real viewport
    assert.ok(o.vp.w === W && o.vp.h <= H && o.vp.h > H - 150, `viewport ${o.vp.w}x${o.vp.h}`);
    assert.ok(Math.abs(f.w - o.vp.w) < 2 && Math.abs(f.h - o.vp.h) < 2, `frame ${f.w}x${f.h}`);
    assert.ok(Math.abs(o.tile.x - f.x) < 1 && Math.abs(o.tile.y - f.y) < 1, 'tile at frame origin');
    assert.ok(Math.abs(o.tile.w - f.w) < 1 && Math.abs(o.tile.h - f.h) < 1, `tile ${o.tile.w}x${o.tile.h}`);
    assert.equal(o.fit, 'contain');
    assert.equal(o.radius, '0px');
  });

  test(`speaker ${tag}: two small tiles sit on the left edge, on top of the speaker`, { skip }, () => {
    const o = measure(speaker, css, speakerProbe, size);
    const f = o.layout;
    assert.equal(o.small.length, 2);
    for (const s of o.small) {
      assert.ok(Math.abs(s.x - (f.x + 0.015 * f.w)) < 1, `x ${s.x}`);
      assert.ok(Math.abs(s.w - 0.13 * f.w) < 1, `w ${s.w}`);
      assert.ok(Math.abs(s.h - (s.w * 9) / 16) < 1, `h ${s.h}`);
      assert.ok(inside(s, f), 'inside frame');
      assert.ok(s.hit, 'small tile is on top of the speaker tile');
    }
    assert.ok(!overlap(o.small[0], o.small[1]), 'no mutual overlap');
  });

  test(`speaker ${tag}: six small tiles: four left, two right, top aligned, centre band free`, { skip }, () => {
    const o = measure(speakerN(6), css, speakerProbe, size);
    const f = o.layout;
    const left = o.small.slice(0, 4);
    const right = o.small.slice(4);
    for (const s of left) assert.ok(Math.abs(s.x - (f.x + 0.015 * f.w)) < 1, `left x ${s.x}`);
    for (const s of right) assert.ok(Math.abs(s.x + s.w - (f.x + f.w - 0.015 * f.w)) < 1, `right edge ${s.x + s.w}`);
    assert.ok(Math.abs(right[0].y - left[0].y) < 1, 'right column top aligned with left column');
    for (let a = 0; a < o.small.length; a++) {
      assert.ok(inside(o.small[a], f), `tile ${a} inside frame`);
      assert.ok(o.small[a].hit, `tile ${a} on top`);
      assert.ok(o.small[a].x + o.small[a].w <= f.x + 0.25 * f.w || o.small[a].x >= f.x + 0.75 * f.w, `tile ${a} outside centre band`);
      for (let b = a + 1; b < o.small.length; b++) assert.ok(!overlap(o.small[a], o.small[b]), `tiles ${a}/${b} overlap`);
    }
  });

  test(`speaker ${tag}: twelve small tiles: exactly eight visible, the rest hidden, no scrolling`, { skip }, () => {
    const o = measure(speakerN(12), css, speakerProbe, size);
    const f = o.layout;
    const visible = o.small.filter((s) => s.vis === 'visible');
    assert.equal(visible.length, 8);
    for (const s of o.small.slice(8)) assert.equal(s.vis, 'hidden');
    const mid = f.x + f.w / 2;
    assert.equal(visible.filter((s) => s.x < mid).length, 4);
    assert.equal(visible.filter((s) => s.x >= mid).length, 4);
    assert.ok(o.carousel.sh <= o.carousel.ch + 1 || o.carousel.overflow === 'visible', 'carousel does not scroll');
    for (const s of visible) {
      assert.ok(inside(s, f));
      assert.ok(s.x + s.w <= f.x + 0.25 * f.w || s.x >= f.x + 0.75 * f.w, 'outside centre band');
    }
  });
}

test('speaker without overrides is cropped (control: object-fit is cover without the override)', { skip }, () => {
  const stock = css.replace(/[^{}]*\.roomContainer \.lk-focus-layout[^{}]*\{[^}]*\}/g, '');
  const o = measure(speaker, stock, speakerProbe, [1280, 720]);
  assert.equal(o.fit, 'cover');
});

test('grid layout geometry is identical with and without the overrides', { skip }, () => {
  const grid = `<div class="roomContainer"><div class="lk-grid-layout-wrapper"><div class="lk-grid-layout" data-lk-user-count="4">${tile()}${tile()}${tile()}${tile()}</div></div></div>`;
  const probe = `out.boxes=[...document.querySelectorAll('.lk-grid-layout .lk-participant-tile')].map(e=>{const r=e.getBoundingClientRect();return [r.x,r.y,r.width,r.height];});out.fit=getComputedStyle(document.querySelector('video')).objectFit;`;
  const stock = css.replace(/[^{}]*\.roomContainer \.lk-focus-layout[^{}]*\{[^}]*\}/g, '');
  for (const size of SIZES) {
    const a = measure(grid, css, probe, size);
    const b = measure(grid, stock, probe, size);
    assert.equal(a.boxes.length, 4);
    assert.deepEqual(a, b);
  }
});
