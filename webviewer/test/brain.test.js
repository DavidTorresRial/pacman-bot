const test = require("node:test");
const assert = require("node:assert");
const brain = require("../brain");

const { COLS, ROWS } = brain;

/** Builds a decided-upon frame from ASCII rows padded into the 15x19 board. */
function frame(rows, extra = {}) {
  const cell = new Int8Array(COLS * ROWS).fill(1);
  let pcol = -1, prow = -1, gcol = -1, grow = -1, edible = false;
  rows.forEach((line, r) => [...line].forEach((ch, c) => {
    const i = r * COLS + c;
    cell[i] = ch === "#" ? 1 : ch === "." ? 2 : 0;
    if (ch === "P") { pcol = c; prow = r; }
    if (ch === "G" || ch === "E") { gcol = c; grow = r; edible = ch === "E"; }
  }));
  return { cell, pcol, prow, gcol, grow, edible, food: 100, mapReady: true, menu: false, ...extra };
}

test("action bytes match the phone protocol", () => {
  assert.strictEqual(brain.actionByte("NONE", false), 0);
  assert.strictEqual(brain.actionByte("UP", false), 1);
  assert.strictEqual(brain.actionByte("RIGHT", false), 4);
  assert.strictEqual(brain.actionByte("UP", true), 5);
  assert.strictEqual(brain.actionByte("RIGHT", true), 8);
});

test("frames are reassembled from arbitrary TCP chunks", () => {
  const rgb = Buffer.from([1, 2, 3, 4, 5, 6]);
  const msg = Buffer.alloc(4 + 4 + rgb.length);
  msg.writeInt32BE(4 + rgb.length, 0); msg.writeUInt16BE(2, 4); msg.writeUInt16BE(1, 6); rgb.copy(msg, 8);
  const got = [];
  let rest = brain.readFrames(msg.subarray(0, 5), (w, h, p) => got.push([w, h, [...p]]));
  assert.strictEqual(got.length, 0);
  rest = brain.readFrames(Buffer.concat([rest, msg.subarray(5), msg]), (w, h, p) => got.push([w, h, [...p]]));
  assert.deepStrictEqual(got, [[2, 1, [1, 2, 3, 4, 5, 6]], [2, 1, [1, 2, 3, 4, 5, 6]]]);
  assert.strictEqual(rest.length, 0);
});

test("a screen without black corridors is treated as a menu", () => {
  brain.resetAll();
  const w = 360, h = 732, rgb = Buffer.alloc(w * h * 3);
  for (let i = 0; i < w * h; i++) { rgb[i * 3] = 120; rgb[i * 3 + 1] = 30; rgb[i * 3 + 2] = 60; }   // maroon bricks
  assert.strictEqual(brain.vision(rgb, w, h).menu, true);
});

test("does nothing until the map is ready", () => {
  brain.resetAll();
  assert.deepStrictEqual(brain.decide(frame(["#####", "#P..#", "#####"], { mapReady: false })), ["NONE", false]);
});

test("moves along the corridor towards food and never into a wall", () => {
  brain.resetAll();
  const [move] = brain.decide(frame(["#######", "#P....#", "#######"]));
  assert.strictEqual(move, "RIGHT");
});

test("runs away from a close ghost", () => {
  brain.resetAll();
  const [move] = brain.decide(frame([
    "#########",
    "#G.P....#",
    "#.#####.#",
    "#.......#",
    "#########",
  ]));
  assert.strictEqual(move, "RIGHT");
});

test("turns are held, straight runs are taps", () => {
  brain.resetAll();
  const rows = ["#####", "#P..#", "###.#", "###.#", "#####"];
  assert.deepStrictEqual(brain.decide(frame(rows)), ["RIGHT", false]);
  const atCorner = frame(["#####", "#..P#", "###.#", "###.#", "#####"]);
  atCorner.cell[1 * COLS + 1] = 0; atCorner.cell[1 * COLS + 2] = 0;   // already eaten
  assert.deepStrictEqual(brain.decide(atCorner), ["DOWN", true]);
});
