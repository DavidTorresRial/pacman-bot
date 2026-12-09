// PacmanBot live viewer.
//
// Serves on the PC what the bot writes on the phone (LIVE.json, LIVE.png,
// MASTER_ROUTE.png, CALIB.jsonl), pulling the files over adb on every request.
// Nothing extra runs on the phone: adb is the transport.
//
//   node server.js                    -> http://localhost:8090
//   SERIAL=<device> node server.js    (only if more than one device is connected)
const http = require("http");
const path = require("path");
const { execFile } = require("child_process");

const ADB = process.env.ADB ||
  path.join(process.env.LOCALAPPDATA || "", "Android", "Sdk", "platform-tools", "adb.exe");
const SERIAL = process.env.SERIAL || "";
const DIR = "/storage/emulated/0/Android/data/com.davidtorresrial.pacmanbot/files";
const PORT = Number(process.env.PORT || 8090);

function adb(args, binary, cb) {
  const full = SERIAL ? ["-s", SERIAL, ...args] : args;
  execFile(ADB, full,
    { encoding: binary ? "buffer" : "utf8", maxBuffer: 8 * 1024 * 1024 },
    (err, stdout) => cb(err, stdout));
}

const pull = (file, binary, cb) => adb(["exec-out", "cat", `${DIR}/${file}`], binary, cb);

const server = http.createServer((req, res) => {
  const url = req.url.split("?")[0];
  if (url === "/" || url === "/index.html") {
    res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
    res.end(PAGE);
    return;
  }
  if (url === "/live.json") {
    pull("LIVE.json", false, (err, out) => {
      if (err) { res.writeHead(503); res.end("{}"); return; }
      res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(out);
    });
    return;
  }
  if (url === "/presses") {
    // Last 30 D-pad presses from the calibration log.
    adb(["exec-out", "tail", "-n", "30", `${DIR}/CALIB.jsonl`], false, (err, out) => {
      res.writeHead(200, { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" });
      res.end(err || !out || /No such file/.test(out) ? "" : out);
    });
    return;
  }
  if (url === "/live.png" || url === "/master.png") {
    pull(url === "/master.png" ? "MASTER_ROUTE.png" : "LIVE.png", true, (err, out) => {
      if (err) { res.writeHead(503); res.end(); return; }
      res.writeHead(200, { "Content-Type": "image/png", "Cache-Control": "no-store" });
      res.end(out);
    });
    return;
  }
  res.writeHead(404); res.end();
});

server.listen(PORT, () => {
  console.log(`PacmanBot viewer -> http://localhost:${PORT}${SERIAL ? `  (device ${SERIAL})` : ""}`);
});

const PAGE = `<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>PacmanBot viewer</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body { margin:0; font: 12px ui-monospace, "Cascadia Code", Consolas, monospace;
         background:#0f0f0e; color:#e6e4dc; display:flex; flex-direction:column; height:100vh; overflow:hidden; }
  header { padding:6px 12px; border-bottom:1px solid #2a2a27; display:flex; gap:8px; align-items:center; flex-wrap:wrap; }
  header b { color:#e3b341; margin-right:6px; }
  .pill { padding:1px 8px; border-radius:4px; background:#1b1b19; border:1px solid #2a2a27; white-space:nowrap; }
  .on { color:#7fd18b; border-color:#2f5e36; } .off { color:#f08a80; border-color:#6b2c27; }
  button { font:inherit; background:#1b1b19; color:#e6e4dc; border:1px solid #3a3a36; border-radius:4px; padding:1px 8px; cursor:pointer; }
  main { flex:1; min-height:0; display:grid; gap:10px; padding:10px; grid-template-columns:auto auto 1fr; }
  .card { border:1px solid #2a2a27; border-radius:6px; padding:8px; min-height:0; min-width:0; display:flex; flex-direction:column; }
  .card h2 { margin:0 0 6px; font-size:11px; color:#a19f95; font-weight:600; display:flex; justify-content:space-between; gap:6px; }
  canvas, .card img { max-height:100%; max-width:100%; margin:0 auto; display:block; border-radius:4px; background:#000; image-rendering:pixelated; }
  .legend { font-size:10px; color:#a19f95; margin-top:6px; line-height:1.6; }
  .legend span { margin-right:10px; white-space:nowrap; }
  #data { display:grid; grid-template-columns:auto 1fr; gap:1px 12px; align-content:start; }
  #data .k { color:#a19f95; } #data .v { text-align:right; }
  #data .sec { grid-column:1/-1; color:#e3b341; margin-top:6px; border-top:1px solid #2a2a27; padding-top:4px; }
  #log { margin:4px 0 0; flex:1; min-height:60px; overflow:auto; font-size:11px; line-height:1.4; white-space:pre; color:#c9d8c4; }
</style></head><body>
<header>
  <b>PacmanBot</b>
  <span id="conn" class="pill off">no data</span>
  <span class="pill">mode <b id="mode">-</b></span>
  <span class="pill">food <b id="food">-</b></span>
  <span class="pill">move <b id="move">-</b></span>
  <span class="pill">pending <b id="pend">-</b></span>
  <span id="mapr" class="pill">map -</span>
  <span id="lost" class="pill">lost -</span>
</header>
<main>
  <div class="card">
    <h2>What the bot sees</h2>
    <canvas id="cv" width="300" height="380"></canvas>
    <div class="legend">
      <span style="color:#f3ae00">&#9632; wall</span><span style="color:#e61e1e">&#9679; food</span>
      <span style="color:#ff00dc">&#9670; power-up</span><span style="color:#3cdc3c">&#9632; player</span>
      <span style="color:#3ca0ff">&#9632; ghost</span><span style="color:#00e6ff">&mdash; route</span>
      <span style="color:#2f6b3a">&#9617; visited</span><span style="color:#ffff00">&#10005; goal</span>
    </div>
  </div>
  <div class="card">
    <h2><span>Screen: <span id="imgmode">raw</span></span><button id="tgl">raw / overlay</button></h2>
    <img id="shot" alt="screen">
  </div>
  <div class="card">
    <h2>State</h2>
    <div id="data"></div>
    <h2 style="margin-top:10px">Last D-pad presses</h2>
    <pre id="log">loading...</pre>
  </div>
</main>
<script>
const cv = document.getElementById('cv'), ctx = cv.getContext('2d');
const $ = id => document.getElementById(id);
let imgSrc = 'live';
$('tgl').onclick = () => {
  imgSrc = imgSrc === 'live' ? 'master' : 'live';
  $('imgmode').textContent = imgSrc === 'live' ? 'raw' : 'overlay (every 3 s)';
  refreshShot();
};

async function tick() {
  try {
    const s = await (await fetch('/live.json', { cache: 'no-store' })).json();
    if (!s || !s.cols) { $('conn').textContent = 'no data'; $('conn').className = 'pill off'; return; }
    $('conn').textContent = 'live'; $('conn').className = 'pill on';
    $('mode').textContent = s.mode; $('food').textContent = s.food;
    $('move').textContent = s.move + (s.hold ? ' (hold)' : ''); $('pend').textContent = s.pending;
    $('mapr').textContent = s.mapReady ? 'map ready' : 'mapping'; $('mapr').className = 'pill ' + (s.mapReady ? 'on' : 'off');
    $('lost').textContent = 'lost ' + s.lost; $('lost').className = 'pill ' + (s.lost > 0 ? 'off' : 'on');
    draw(s); fill(s);
  } catch (e) { $('conn').textContent = 'no connection'; $('conn').className = 'pill off'; }
}

const row = (k, v, color) => '<div class="k">' + k + '</div><div class="v"' + (color ? ' style="color:' + color + '"' : '') + '>' + v + '</div>';
function fill(s) {
  const r1 = x => x == null ? '-' : Math.round(x * 10) / 10;
  let h = '<div class="sec">Player</div>';
  h += row('cell', '(' + s.pcol + ',' + s.prow + ')', s.pcol < 0 ? '#f08a80' : null);
  h += row('screen px', '(' + s.px + ',' + s.py + ')');
  h += row('detection', s.real ? 'real' : 'held', s.real ? null : '#f08a80');
  h += '<div class="sec">Ghost</div>';
  h += row('cell', '(' + s.gcol + ',' + s.grow + ')', s.gcol < 0 ? '#f08a80' : null);
  h += row('corridor distance', s.ghostDist);
  h += row('edible', s.edible, s.edible ? '#7fd18b' : null);
  h += '<div class="sec">Decision</div>';
  h += row('mode', s.mode); h += row('move', s.move);
  h += row('goal', '(' + s.tcol + ',' + s.trow + ')');
  h += row('route length', s.path ? s.path.length : 0);
  h += '<div class="sec">Grid (capture px)</div>';
  h += row('origin', '(' + r1(s.ox) + ',' + r1(s.oy) + ')');
  h += row('cell', r1(s.cw) + ' x ' + r1(s.ch));
  h += '<div class="sec">Tracking health</div>';
  h += row('player samples', s.samples);
  h += row('best cell', s.best, s.best < 5 ? '#f08a80' : null);
  h += row('build', s.ver);
  $('data').innerHTML = h;
}

function draw(s) {
  const cols = s.cols, rows = s.rows, cell = s.cell, vis = s.visited || '';
  const cs = Math.floor(Math.min(cv.width / cols, cv.height / rows));
  ctx.fillStyle = '#000'; ctx.fillRect(0, 0, cv.width, cv.height);
  for (let r = 0; r < rows; r++) for (let c = 0; c < cols; c++) {
    const i = r * cols + c, v = cell.charCodeAt(i) - 48, x = c * cs, y = r * cs;
    if (v === 1) { ctx.fillStyle = '#f3ae00'; ctx.fillRect(x, y, cs, cs); continue; }
    ctx.fillStyle = '#0c0c0c'; ctx.fillRect(x, y, cs, cs);
    if (vis.charCodeAt(i) - 48 === 1) { ctx.fillStyle = 'rgba(60,180,90,0.18)'; ctx.fillRect(x, y, cs, cs); }
    if (v === 2) { ctx.fillStyle = '#e61e1e'; dot(x + cs / 2, y + cs / 2, cs * 0.16); }
    else if (v === 3) { ctx.fillStyle = '#ff00dc'; dot(x + cs / 2, y + cs / 2, cs * 0.32); }
  }
  if (s.path && s.path.length > 1) {
    ctx.strokeStyle = '#00e6ff'; ctx.lineWidth = Math.max(2, cs * 0.18); ctx.beginPath();
    s.path.forEach((p, i) => { const px = (p % cols + 0.5) * cs, py = ((p / cols | 0) + 0.5) * cs; i ? ctx.lineTo(px, py) : ctx.moveTo(px, py); });
    ctx.stroke();
  }
  if (s.tcol >= 0) {
    ctx.strokeStyle = '#ffff00'; ctx.lineWidth = 2; const x = s.tcol * cs, y = s.trow * cs;
    ctx.beginPath(); ctx.moveTo(x, y); ctx.lineTo(x + cs, y + cs); ctx.moveTo(x + cs, y); ctx.lineTo(x, y + cs); ctx.stroke();
  }
  if (s.pcol >= 0) { ctx.strokeStyle = '#3cdc3c'; ctx.lineWidth = 3; ctx.strokeRect(s.pcol * cs + 2, s.prow * cs + 2, cs - 4, cs - 4); }
  if (s.gcol >= 0) { ctx.strokeStyle = s.edible ? '#fff' : '#3ca0ff'; ctx.lineWidth = 3; ctx.strokeRect(s.gcol * cs + 2, s.grow * cs + 2, cs - 4, cs - 4); }
}
function dot(x, y, r) { ctx.beginPath(); ctx.arc(x, y, r, 0, 7); ctx.fill(); }

function refreshShot() { $('shot').src = '/' + imgSrc + '.png?t=' + Date.now(); }
async function refreshLog() {
  try {
    const t = await (await fetch('/presses', { cache: 'no-store' })).text();
    const lines = t.trim().split('\\n').filter(l => l.startsWith('{"n"')).map(l => {
      const p = JSON.parse(l);
      return '#' + p.n + '  ' + (p.act + (p.hold ? ' hold' : '')).padEnd(13) + p.mode.padEnd(14) + 'at (' + p.p + ')  ghost ' + p.ghostDist;
    });
    $('log').textContent = lines.reverse().join('\\n') || '(no presses yet)';
  } catch (e) {}
}
setInterval(tick, 200); setInterval(refreshShot, 400); setInterval(refreshLog, 1000);
tick(); refreshShot(); refreshLog();
</script></body></html>`;
