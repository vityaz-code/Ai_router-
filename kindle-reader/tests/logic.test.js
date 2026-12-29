// Run with: node --test tests/*.test.js
const test = require("node:test");
const assert = require("node:assert/strict");

require("../extension/logic.js");
const logic = globalThis.pageReaderLogic;

const crops = { cropTop: 0.08, cropBottom: 0.08 };

test("settings: valid values are restored, others fall back", () => {
  const voices = { "fr-FR-DeniseNeural": "", "de-DE-KatjaNeural": "" };
  const rates = { "+0%": "", "+25%": "" };
  const parse = (stored) => logic.parseSettings(stored, voices, rates);

  const saved = {
    voice: "de-DE-KatjaNeural", rate: "+25%", autoTurn: true, cropTop: 0, cropBottom: 0.12,
  };
  assert.deepEqual(parse(saved), saved);
  assert.deepEqual(parse({}), logic.DEFAULTS);
  assert.deepEqual(parse(undefined), logic.DEFAULTS);
  assert.deepEqual(
    parse({ voice: "toString", rate: 1, autoTurn: "yes", cropTop: 0.9, cropBottom: NaN }),
    logic.DEFAULTS,
  );
  assert.equal(logic.DEFAULTS.autoTurn, false);
});

test("shortcuts: only plain Alt with P, N or S", () => {
  const press = (code, extra) => logic.shortcutFor({ altKey: true, code, ...extra });
  assert.equal(press("KeyP"), "play");
  assert.equal(press("KeyN"), "next");
  assert.equal(press("KeyS"), "stop");
  assert.equal(press("KeyP", { key: "π" }), "play");
  assert.equal(press("KeyX"), null);
  assert.equal(press("KeyP", { altKey: false }), null);
  for (const modifier of ["ctrlKey", "metaKey", "shiftKey"]) {
    assert.equal(press("KeyP", { [modifier]: true }), null, modifier);
  }
});

test("text fields: typing is recognized, buttons and checkboxes are not", () => {
  const element = (localName, extra = {}, role = null) =>
    ({ localName, getAttribute: () => role, ...extra });
  for (const field of [
    element("input", { type: "text" }), element("input", { type: "search" }),
    element("input", { type: "number" }), element("textarea"),
    element("div", { isContentEditable: true }), element("div", {}, "textbox"),
  ]) assert.equal(logic.isTextField(field), true);
  for (const other of [
    null, element("body"), element("button"), element("input", { type: "checkbox" }),
  ]) assert.equal(logic.isTextField(other), false);
});

test("crop: whole window, and pinch-zoomed parts of it", () => {
  const close = (actual, top, bottom) => {
    assert.ok(Math.abs(actual.crop_top - top) < 1e-9, JSON.stringify(actual));
    assert.ok(Math.abs(actual.crop_bottom - bottom) < 1e-9, JSON.stringify(actual));
  };
  close(logic.cropFor({ top: 0, height: 1000 }, 1000, crops), 0.08, 0.08);
  close(logic.cropFor({ top: 50, height: 500 }, 1000, crops), 0.06, 0);
  close(logic.cropFor({ top: 500, height: 500 }, 1000, crops), 0, 0.16);
  close(logic.cropFor({ top: 200, height: 500 }, 1000, crops), 0, 0);
});

test("margins: toolbar and footer are excluded from page turns", () => {
  const inMargins = (top, height) => logic.isInMargins({ top, height }, 1000, crops);
  assert.equal(inMargins(10, 40), true);
  assert.equal(inMargins(950, 40), true);
  assert.equal(inMargins(480, 40), false);
  assert.equal(inMargins(0, 1000), false); // a full-height page-turn strip
  assert.equal(inMargins(0, 0), false); // hidden, so its position is unknown
});

test("settling: waits for changes to stop and images to load, within limits", () => {
  const settled = (elapsed, sinceChange, imagesLoaded = true) =>
    logic.isSettled({ elapsed, sinceChange, imagesLoaded });
  assert.equal(settled(200, 200), false);
  assert.equal(settled(400, 100), false);
  assert.equal(settled(700, 300), true);
  assert.equal(settled(700, 300, false), false);
  assert.equal(settled(1100, null), false);
  assert.equal(settled(1200, null), true);
  assert.equal(settled(5000, 10, false), true);
});

test("wordAt: the last word that has started", () => {
  const words = [{ start: 0.5 }, { start: 1 }, { start: 1 }, { start: 2 }];
  assert.deepEqual([0, 0.5, 0.9, 1, 1.9, 9].map((t) => logic.wordAt(words, t)),
    [-1, 0, 0, 2, 2, 3]);
  assert.equal(logic.wordAt([], 1), -1);
});
