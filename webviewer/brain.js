// ============================================================================
//  PacmanBot remote brain (Node.js, no dependencies).
//
//  The phone only captures the screen and presses the D-pad; vision and AI run
//  here, so they can be changed and inspected without rebuilding the APK.
//  The phone connects over USB:   adb reverse tcp:8091 tcp:8091
//
//    phone -> 8091 :  [int32 len][int16 w][int16 h][RGB w*h*3]
//    PC    -> phone:  [1 byte]  0 release, 1-4 tap U/D/L/R, 5-8 hold U/D/L/R, 9 play again
//
//  Live view of what it sees and decides: http://localhost:8090
//
//  This is a lighter port of the Kotlin pipeline (core/MazeVision.kt and
//  core/PacmanAI.kt), written to iterate on the algorithm quickly. The Kotlin
//  version on the phone is the reference implementation.
// ============================================================================
const net = require("net");
const http = require("http");

// Board grid measured on the 360x732 capture (same as Board.kt).
const COLS = 15, ROWS = 19, OX = 37.5, OY = 185.5, CELL = 19;
const WALL = 1, FOOD = 2;

// ============================ VISION ============================
const isGold = (r, g, b) => r > 140 && g * 2 > r && b * 5 < r * 2;
const isPlayer = (r, g, b) => r > 30 && r * 100 >= g * 95 && g * 5 > r * 3 && g * 100 >= b * 95 &&
  g * 25 > b * 27 && b * 5 > r * 2 && b * 20 < r * 17;
const isBlue = (r, g, b) => b > 30 && b * 10 > r * 13 && b * 10 > g * 12;

// Map memory, reset on a new round or menu.
const V = {
  everOpen: new Uint8Array(COLS * ROWS),   // proven corridor (food / sprite seen): latched
  foodState: new Uint8Array(COLS * ROWS),  // food remembered until eaten
  snapshot: new Int8Array(COLS * ROWS).fill(-1),
  mapStable: 0, prevFood: -1, foodStable: 0, mapReady: false, wasMenu: false,
  lastP: -1, lostFrames: 0,
};

function resetMap() {
  V.everOpen.fill(0); V.foodState.fill(0); V.snapshot.fill(-1);
  V.mapStable = 0; V.mapReady = false;
}

function vision(rgb, w, h) {
  const n = COLS * ROWS;
  const gold = new Int16Array(n), blk = new Int16Array(n), red = new Int16Array(n);
  const blue = new Int16Array(n), plr = new Int16Array(n), white = new Int16Array(n), struct = new Int16Array(n);
  const px = new Float64Array(n), py = new Float64Array(n);
  const ex = [], ey = [], wx = [], wy = [];
  let blackTot = 0, sampTot = 0;
  const x0 = Math.max(0, Math.floor(OX)), x1 = Math.min(w, Math.floor(OX + COLS * CELL));
  const y0 = Math.max(0, Math.floor(OY)), y1 = Math.min(h, Math.floor(OY + ROWS * CELL));
  for (let y = y0; y < y1; y += 2) {
    const cr = Math.floor((y - OY) / CELL);
    for (let x = x0; x < x1; x += 2) {
      const cc = Math.floor((x - OX) / CELL);
      if (cc < 0 || cc >= COLS || cr < 0 || cr >= ROWS) continue;
      const i = cr * COLS + cc, o = (y * w + x) * 3;
      const r = rgb[o], g = rgb[o + 1], b = rgb[o + 2];
      sampTot++;
      if (isBlue(r, g, b)) { blue[i]++; ex.push(x); ey.push(y); }
      else if (r > 225 && g > 225 && b > 225) { white[i]++; wx.push(x); wy.push(y); }
      else if (r > 150 && r > g * 2 && r > b * 2) { red[i]++; }
      else if (isPlayer(r, g, b)) { plr[i]++; px[i] += x; py[i] += y; }
      else if (r < 75 && g < 75 && b < 75) { blk[i]++; blackTot++; }
      else if (isGold(r, g, b)) { gold[i]++; }
      else struct[i]++;
    }
  }
  const menu = !(sampTot > 0 && blackTot * 100 >= sampTot * 18);

  // Do not learn the map until it is ready (the round intro is drawn dimmed).
  if (!V.mapReady) V.everOpen.fill(0);

  const cell = new Int8Array(n);
  let food = 0;
  for (let i = 0; i < n; i++) {
    if (red[i] >= 2) V.foodState[i] = 1;
    const hasFood = V.foodState[i] === 1;
    // Corridor = food or a sprite on it (sprites only move along corridors). Latched.
    if (hasFood || plr[i] >= 3 || blue[i] >= 3 || white[i] >= 3) V.everOpen[i] = 1;
    // Empty corridor: almost all black, no coloured structure (per frame, not latched).
    const pure = blk[i] >= 30 && (gold[i] + struct[i]) <= 8;
    if (hasFood) { cell[i] = FOOD; food++; }
    else if (V.everOpen[i] || pure) cell[i] = 0;
    else cell[i] = WALL;
  }

  // Player: densest cell of bun-coloured samples (ignoring gold-heavy cells).
  let pc = -1, pcnt = 0;
  for (let i = 0; i < n; i++) if (plr[i] > pcnt && gold[i] < 4) { pcnt = plr[i]; pc = i; }
  let pcol = -1, prow = -1, pxp = -1, pyp = -1;
  if (pc >= 0 && pcnt >= 5) {
    pcol = pc % COLS; prow = (pc / COLS) | 0;
    pxp = Math.round(px[pc] / plr[pc]); pyp = Math.round(py[pc] / plr[pc]);
    V.lastP = pc; V.lostFrames = 0;
  } else {
    V.lostFrames++;
    if (V.lostFrames <= 12 && V.lastP >= 0) { pcol = V.lastP % COLS; prow = (V.lastP / COLS) | 0; }
  }
  if (pcol >= 0) { const i = prow * COLS + pcol; cell[i] = 0; V.everOpen[i] = 1; V.foodState[i] = 0; }

  // Ghost: blue body = normal, clustered white eyes = edible.
  let gcol = -1, grow = -1, edible = false;
  const centroid = (xs, ys) => [xs.reduce((a, c) => a + c, 0) / xs.length, ys.reduce((a, c) => a + c, 0) / ys.length];
  const toCell = (mx, my) => [
    Math.min(COLS - 1, Math.max(0, Math.floor((mx - OX) / CELL))),
    Math.min(ROWS - 1, Math.max(0, Math.floor((my - OY) / CELL))),
  ];
  if (ex.length >= 3) { [gcol, grow] = toCell(...centroid(ex, ey)); }
  else if (wx.length >= 5) { [gcol, grow] = toCell(...centroid(wx, wy)); edible = true; }
  if (gcol >= 0) { const i = grow * COLS + gcol; cell[i] = 0; V.everOpen[i] = 1; }

  // Map ready: stable classification + stable food + full board + player seen.
  let changes = 0;
  for (let i = 0; i < n; i++) { const wc = cell[i] === WALL ? 1 : 0; if (V.snapshot[i] !== wc) { changes++; V.snapshot[i] = wc; } }
  V.mapStable = changes === 0 ? V.mapStable + 1 : 0;
  V.foodStable = Math.abs(food - V.prevFood) <= 3 ? V.foodStable + 1 : 0; V.prevFood = food;

  if (menu) { V.mapReady = false; V.mapStable = 0; }
  else if (V.wasMenu) resetMap();
  V.wasMenu = menu;

  if (!V.mapReady && V.mapStable >= 12 && V.foodStable >= 10 && food >= 60 && pcol >= 0) V.mapReady = true;

  return { cell, pcol, prow, px: pxp, py: pyp, gcol, grow, edible, food, mapReady: V.mapReady, menu };
}

// ============================ AI ============================
const DIRS = [[0, -1, "UP"], [0, 1, "DOWN"], [-1, 0, "LEFT"], [1, 0, "RIGHT"]];
const visited = new Uint8Array(COLS * ROWS);
let committed = "NONE", heading = "NONE", lastDecisionCell = -1, target = -1, backCell = -1;

const idx = (c, r) => r * COLS + c;
const blocked = (f, i) => f.cell[i] === WALL;

function bfs(f, start, avoidBack) {
  const d = new Int16Array(COLS * ROWS).fill(-1); d[start] = 0; const q = [start];
  for (let h = 0; h < q.length; h++) {
    const cur = q[h], cc = cur % COLS, cr = (cur / COLS) | 0;
    for (const [dx, dy] of DIRS) {
      const nc = cc + dx, nr = cr + dy;
      if (nc < 0 || nc >= COLS || nr < 0 || nr >= ROWS) continue;
      const ni = nr * COLS + nc;
      if (avoidBack && cur === start && ni === backCell) continue;
      if (d[ni] !== -1 || blocked(f, ni)) continue;
      d[ni] = d[cur] + 1; q.push(ni);
    }
  }
  return d;
}

// Nearest unvisited walkable cell, preferring cells far from the ghost.
function pickTarget(f, dist) {
  const gd = f.gcol >= 0 && !f.edible ? bfs(f, idx(f.gcol, f.grow), false) : null;
  let best = -1, bestScore = -1e9;
  for (let i = 0; i < COLS * ROWS; i++) {
    if (visited[i] || f.cell[i] === WALL || dist[i] < 1) continue;
    let s = -dist[i] * 10;
    if (f.cell[i] === FOOD) s += 1;
    if (gd) { const g = gd[i] < 0 ? 99 : gd[i]; s += Math.min(g, 10) * 2.5; if (g <= 3) s -= (4 - g) * 30; }
    if (s > bestScore) { bestScore = s; best = i; }
  }
  return best;
}

/** Returns [move, hold]. One decision per cell; turns are held, straight runs are taps. */
function decide(f) {
  if (!f.mapReady || f.pcol < 0) { committed = "NONE"; heading = "NONE"; return ["NONE", false]; }
  const pCell = idx(f.pcol, f.prow);
  visited[pCell] = 1;

  if (pCell !== lastDecisionCell || committed === "NONE") {
    lastDecisionCell = pCell;
    // No U-turns.
    backCell = -1;
    if (heading !== "NONE") {
      const dh = DIRS.find(d => d[2] === heading);
      const bc = f.pcol - dh[0], br = f.prow - dh[1];
      if (bc >= 0 && bc < COLS && br >= 0 && br < ROWS) backCell = br * COLS + bc;
    }
    let goal = -1;
    if (f.gcol >= 0) {
      const gCell = idx(f.gcol, f.grow);
      const gd = bfs(f, gCell, false);
      const dGhost = gd[pCell];
      if (f.edible) goal = gCell;
      else if (dGhost >= 0 && dGhost <= 3) {
        // Flee: the reachable cell farthest from the ghost.
        const pd = bfs(f, pCell, false);
        let bestG = -1;
        for (let i = 0; i < COLS * ROWS; i++) { if (pd[i] < 0) continue; const g = gd[i] < 0 ? 99 : gd[i]; if (g > bestG) { bestG = g; goal = i; } }
      }
    }
    if (goal < 0) {
      const dist = bfs(f, pCell, true);
      if (!(target >= 0 && !visited[target] && f.cell[target] !== WALL && dist[target] >= 1)) target = pickTarget(f, dist);
      goal = target;
    }
    // First step: go downhill on the distance field computed FROM the goal.
    committed = "NONE";
    if (goal >= 0 && goal !== pCell) {
      const dg = bfs(f, goal, false);
      if (dg[pCell] >= 0) {
        let bestMove = "NONE", bestD = 1e9;
        for (const [dx, dy, mv] of DIRS) {
          const nc = f.pcol + dx, nr = f.prow + dy;
          if (nc < 0 || nc >= COLS || nr < 0 || nr >= ROWS) continue;
          const ni = nr * COLS + nc;
          if (blocked(f, ni)) continue;
          if (dg[ni] >= 0 && dg[ni] < bestD) { bestD = dg[ni]; bestMove = mv; }
        }
        committed = bestMove;
      }
    }
    if (committed === "NONE") {   // no route: any exit that is not going back
      for (const [dx, dy, mv] of DIRS) {
        const nc = f.pcol + dx, nr = f.prow + dy;
        if (nc < 0 || nc >= COLS || nr < 0 || nr >= ROWS) continue;
        const ni = nr * COLS + nc;
        if (ni !== backCell && !blocked(f, ni)) { committed = mv; break; }
      }
    }
    target = goal;
  }

  const hold = committed !== heading && heading !== "NONE";   // a turn: hold it
  heading = committed;
  return [committed, hold];
}

function actionByte(move, hold) {
  const base = { UP: 1, DOWN: 2, LEFT: 3, RIGHT: 4 }[move];
  if (base === undefined) return 0;
  return hold ? base + 4 : base;
}

/** Splits a TCP stream into frames. Returns the unconsumed tail. */
function readFrames(buf, onFrame) {
  while (buf.length >= 4) {
    const len = buf.readInt32BE(0);
    if (buf.length < 4 + len) break;
    const payload = buf.subarray(4, 4 + len);
    buf = buf.subarray(4 + len);
    onFrame(payload.readUInt16BE(0), payload.readUInt16BE(2), payload.subarray(4));
  }
  return buf;
}

function resetAll() {
  resetMap(); V.lastP = -1; V.lostFrames = 0; V.prevFood = -1; V.foodStable = 0; V.wasMenu = false;
  visited.fill(0); committed = "NONE"; heading = "NONE"; lastDecisionCell = -1; target = -1; backCell = -1;
}

module.exports = { COLS, ROWS, vision, decide, actionByte, readFrames, resetAll };

// ============================ SERVERS ============================
if (require.main === module) {
  const last = {
    w: 0, h: 0, rgb: null, cell: new Int8Array(COLS * ROWS),
    pcol: -1, prow: -1, gcol: -1, grow: -1, edible: false,
    food: 0, mapReady: false, menu: false, move: "NONE", hold: false, target: -1, ms: 0,
  };

  net.createServer(sock => {
    console.log("phone connected");
    sock.setNoDelay(true);
    let buf = Buffer.alloc(0);
    sock.on("data", chunk => {
      buf = readFrames(Buffer.concat([buf, chunk]), (w, h, rgb) => {
        const t0 = Date.now();
        const f = vision(rgb, w, h);
        let move, hold;
        if (f.menu) { move = "PLAY AGAIN"; hold = false; sock.write(Buffer.from([9])); }
        else { [move, hold] = decide(f); sock.write(Buffer.from([actionByte(move, hold)])); }
        Object.assign(last, {
          w, h, rgb: Buffer.from(rgb), cell: f.cell, pcol: f.pcol, prow: f.prow,
          gcol: f.gcol, grow: f.grow, edible: f.edible, food: f.food, mapReady: f.mapReady,
          menu: f.menu, move, hold, target, ms: Date.now() - t0,
        });
      });
    });
    sock.on("close", () => console.log("phone disconnected"));
    sock.on("error", e => console.log("socket error", e.message));
  }).listen(8091, () => console.log("brain listening for frames on 8091 (adb reverse)"));

  http.createServer((req, res) => {
    if (req.url.startsWith("/state")) {
      res.writeHead(200, { "Content-Type": "application/json", "Cache-Control": "no-store" });
      res.end(JSON.stringify({ ...last, rgb: undefined, cols: COLS, rows: ROWS, cell: Array.from(last.cell) }));
    } else if (req.url.startsWith("/frame")) {
      if (!last.rgb) { res.writeHead(503); res.end(); return; }
      res.writeHead(200, { "Content-Type": "application/octet-stream", "Cache-Control": "no-store", "X-W": last.w, "X-H": last.h });
      res.end(last.rgb);
    } else {
      res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" }); res.end(PAGE);
    }
  }).listen(8090, () => console.log("viewer on http://localhost:8090"));
}

const PAGE = `<!doctype html><meta charset=utf-8><title>PacmanBot remote brain</title>
<style>body{margin:0;background:#0f0f0e;color:#e6e4dc;font:12px ui-monospace,monospace}
header{padding:6px 12px;border-bottom:1px solid #2a2a27;display:flex;gap:8px;flex-wrap:wrap;align-items:center}
.p{padding:1px 8px;border-radius:4px;border:1px solid #2a2a27;background:#1b1b19}.on{color:#7fd18b}.off{color:#f08a80}
main{display:flex;gap:12px;padding:12px}canvas{background:#000;border-radius:4px;image-rendering:pixelated}</style>
<header><b style=color:#e3b341>PacmanBot &middot; remote brain</b>
<span id=conn class="p off">no phone</span><span class=p>state <b id=md>-</b></span>
<span class=p>food <b id=fd>-</b></span><span class=p>move <b id=mv>-</b></span><span class=p><b id=ms>-</b> ms</span></header>
<main>
 <div><div>what the bot sees</div><canvas id=map width=300 height=380></canvas></div>
 <div><div>screen</div><canvas id=shot width=180 height=366></canvas></div>
</main>
<script>
const mc=document.getElementById('map'),mx=mc.getContext('2d');
const sc=document.getElementById('shot'),sx=sc.getContext('2d');
const $=i=>document.getElementById(i);
async function tick(){
 try{
  const s=await(await fetch('/state',{cache:'no-store'})).json();
  if(!s.w){$('conn').textContent='no phone';$('conn').className='p off';return;}
  $('conn').textContent='live';$('conn').className='p on';
  $('md').textContent=s.menu?'MENU':(s.mapReady?'PLAYING':'MAPPING');
  $('fd').textContent=s.food;$('mv').textContent=s.move+(s.hold?' (hold)':'');$('ms').textContent=s.ms;
  drawMap(s);
 }catch(e){}
}
function drawMap(s){
 const cs=Math.floor(Math.min(mc.width/s.cols,mc.height/s.rows));
 mx.fillStyle='#000';mx.fillRect(0,0,mc.width,mc.height);
 for(let r=0;r<s.rows;r++)for(let c=0;c<s.cols;c++){
  const v=s.cell[r*s.cols+c],x=c*cs,y=r*cs;
  if(v===1){mx.fillStyle='#f3ae00';mx.fillRect(x,y,cs,cs);}
  else{mx.fillStyle='#0c0c0c';mx.fillRect(x,y,cs,cs);
   if(v===2){mx.fillStyle='#e61e1e';mx.beginPath();mx.arc(x+cs/2,y+cs/2,cs*0.16,0,7);mx.fill();}}
 }
 if(s.target>=0){mx.strokeStyle='#ff0';mx.lineWidth=2;const tc=s.target%s.cols,tr=(s.target/s.cols)|0;
  mx.beginPath();mx.moveTo(tc*cs,tr*cs);mx.lineTo(tc*cs+cs,tr*cs+cs);mx.moveTo(tc*cs+cs,tr*cs);mx.lineTo(tc*cs,tr*cs+cs);mx.stroke();}
 if(s.pcol>=0){mx.strokeStyle='#3cdc3c';mx.lineWidth=3;mx.strokeRect(s.pcol*cs+2,s.prow*cs+2,cs-4,cs-4);}
 if(s.gcol>=0){mx.strokeStyle=s.edible?'#fff':'#3ca0ff';mx.lineWidth=3;mx.strokeRect(s.gcol*cs+2,s.grow*cs+2,cs-4,cs-4);}
}
async function shot(){
 try{
  const r=await fetch('/frame',{cache:'no-store'});if(!r.ok)return;
  const w=+r.headers.get('X-W'),h=+r.headers.get('X-H');
  const buf=new Uint8Array(await r.arrayBuffer());
  sc.width=w;sc.height=h;const img=sx.createImageData(w,h),d=img.data;
  for(let i=0,j=0;i<w*h;i++){d[j++]=buf[i*3];d[j++]=buf[i*3+1];d[j++]=buf[i*3+2];d[j++]=255;}
  sx.putImageData(img,0,0);
 }catch(e){}
}
setInterval(tick,150);setInterval(shot,300);tick();shot();
</script>`;
