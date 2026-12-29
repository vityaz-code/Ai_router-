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
    diagnostics: true,
  };
  assert.deepEqual(parse(saved), saved);
  assert.deepEqual(parse({}), logic.DEFAULTS);
  assert.deepEqual(parse(undefined), logic.DEFAULTS);
  assert.deepEqual(
    parse({
      voice: "toString", rate: 1, autoTurn: "yes", cropTop: "0.2", cropBottom: NaN,
      diagnostics: 1,
    }),
    logic.DEFAULTS,
  );
  assert.equal(parse({ cropTop: 0.9 }).cropTop, 0.4);
  assert.equal(logic.DEFAULTS.autoTurn, false);
  assert.equal(logic.DEFAULTS.diagnostics, false);
});

test("margins: clamped to whole percents from 0 to 40", () => {
  const clamp = (value) => logic.clampCrop(value, 0.08);
  assert.deepEqual([-0.05, 0, 0.11, 0.114, 0.4, 0.7].map(clamp), [0, 0, 0.11, 0.11, 0.4, 0.4]);
  for (const invalid of [NaN, Infinity, undefined, null, "0.2"]) {
    assert.equal(clamp(invalid), 0.08, String(invalid));
  }
});

test("diagnostics: timing, cache, alignment and page turn", () => {
  const stats = {
    ocr_ms: 210, tts_ms: 980, total_ms: 1195, cache_hit: false,
    word_count: 200, aligned_count: 199,
  };
  assert.equal(logic.describeRead({ latency: 1423, stats, turn: "button" }),
    "1.42 s · cache miss (OCR 210 ms, speech 980 ms) · aligned 199/200 (99%) · page turn: button");
  assert.match(logic.describeRead({ latency: 900, stats: { ...stats, ocr_ms: null } }),
    /cache miss \(OCR cached, speech 980 ms\)/);
  assert.equal(
    logic.describeRead({
      latency: 200, stats: { ...stats, ocr_ms: null, tts_ms: null, cache_hit: true },
    }),
    "0.20 s · cache hit · aligned 199/200 (99%)",
  );
  assert.match(logic.describeRead({ latency: 200 }), /no server stats/);
  assert.equal(logic.describeRead({ turn: "button" }), "page turn: button");
  assert.equal(logic.describeRead(), "No page read yet");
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
