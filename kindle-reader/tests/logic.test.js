// Run with: node --test tests/*.test.js
const test = require("node:test");
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const path = require("node:path");

require("../extension/logic.js");
const logic = globalThis.pageReaderLogic;

const crops = { cropTop: 0.08, cropBottom: 0.08 };

test("settings: valid values are restored, others fall back", () => {
  const voices = { "fr-FR-DeniseNeural": "", "de-DE-KatjaNeural": "" };
  const rates = { "+0%": "", "+25%": "" };
  const parse = (stored) => logic.parseSettings(stored, voices, rates);

  const saved = {
    voice: "de-DE-KatjaNeural", rate: "+25%", autoTurn: true, cropTop: 0, cropBottom: 0.12,
    diagnostics: true, highlight: "sentence", tint: "rose",
    archivePages: 12,
  };
  assert.deepEqual(parse(saved), saved);
  assert.deepEqual(parse({}), logic.DEFAULTS);
  assert.deepEqual(parse(undefined), logic.DEFAULTS);
  assert.deepEqual(
    parse({
      voice: "toString", rate: 1, autoTurn: "yes", cropTop: "0.2", cropBottom: NaN,
      diagnostics: 1, highlight: "toString", tint: "blue",
      archivePages: "9",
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

// ---------------------------------------------------------------- highlight

/** Lay out lines of text: 10 px per character, 20 px high, 30 px apart. */
function page(...lines) {
  const words = [];
  lines.forEach((line, row) => {
    const { text, y = row * 30 } = typeof line === "string" ? { text: line } : line;
    let x = 100;
    for (const token of text.split(" ")) {
      words.push({ text: token, x, y, w: token.length * 10, h: 20, start: words.length });
      x += token.length * 10 + 10;
    }
  });
  return words;
}

/** The text of each span. */
function spans(mode, ...lines) {
  const words = page(...lines);
  const groups = logic.groupWords(words, mode);
  assert.deepEqual(groups.spans.flatMap(({ first, last }) =>
    words.slice(first, last + 1)), words, "spans must cover every word once");
  words.forEach((_, i) => {
    const { first, last } = groups.spans[groups.spanOf[i]];
    assert.ok(first <= i && i <= last);
  });
  return groups.spans.map(({ first, last }) =>
    words.slice(first, last + 1).map((word) => word.text).join(" "));
}

test("sentences: end at . ! ? … and keep closing marks", () => {
  assert.deepEqual(
    spans("sentence", "Il part. Elle reste ! « Pourquoi ? » Oui… Non."),
    ["Il part.", "Elle reste !", "« Pourquoi ? »", "Oui…", "Non."],
  );
});

test("sentences: go on after abbreviations and before lowercase", () => {
  assert.deepEqual(spans("sentence", "M. Dupont et J. Verne arrivent. Bien."),
    ["M. Dupont et J. Verne arrivent.", "Bien."]);
  assert.deepEqual(spans("sentence", "« Quoi ? » dit-il. Rien, etc. et voilà."),
    ["« Quoi ? » dit-il.", "Rien, etc. et voilà."]);
});

test("phrases: end at commas, but not after one or two words", () => {
  assert.deepEqual(
    spans("phrase", "Enfin, le petit garçon marchait, puis il dormait. Oui."),
    ["Enfin, le petit garçon marchait,", "puis il dormait.", "Oui."],
  );
});

test("multi-line phrase: one band per line, as wide as its words", () => {
  const words = page("Oui. Le petit garçon", "marchait vers la forêt. Puis");
  const { lines, spans: [, phrase] } = logic.groupWords(words, "phrase");
  assert.deepEqual(lines, [{ top: 0, height: 20 }, { top: 30, height: 20 }]);
  assert.deepEqual(phrase, {
    first: 1, last: 7,
    bands: [{ line: 0, x: 150, w: 150 }, { line: 1, x: 100, w: 230 }],
  });
});

test("without punctuation: divided evenly within the limit", () => {
  const text = (count) => Array.from({ length: count }, (_, i) => `mot${i}`).join(" ");
  const sizes = (mode, count) => spans(mode, text(count)).map((span) => span.split(" ").length);
  assert.deepEqual(sizes("phrase", 8), [8]);
  assert.deepEqual(sizes("phrase", 9), [5, 4]);
  assert.deepEqual(sizes("phrase", 20), [7, 7, 6]);
  assert.deepEqual(sizes("sentence", 31), [16, 15]);
});

test("long sentence: divided at a comma if there is one", () => {
  const text = `${"mot ".repeat(19)}virgule, ${"mot ".repeat(14)}fin.`;
  assert.deepEqual(spans("sentence", text).map((span) => span.split(" ").length), [20, 15]);
});

test("large vertical gap: ends a sentence without punctuation", () => {
  assert.deepEqual(
    spans("sentence", "Chapitre premier", { text: "Il était une", y: 80 },
      { text: "fois un roi", y: 110 }, { text: "très vieux", y: 140 }),
    ["Chapitre premier", "Il était une fois un roi très vieux"],
  );
  // Evenly wide line spacing is not a gap.
  assert.equal(spans("sentence", { text: "un deux", y: 0 }, { text: "trois", y: 60 },
    { text: "quatre", y: 120 }).length, 1);
});

test("lines: a drop cap does not stretch its line, a new column is a new line", () => {
  const words = page("L e petit garçon", "marchait");
  Object.assign(words[0], { h: 50 });
  assert.deepEqual(logic.groupLines(words).lines,
    [{ top: 0, height: 20 }, { top: 30, height: 20 }]);
  const columns = [...page("a b", "c d"), ...page("e f").map((w) => ({ ...w, x: w.x + 500 }))];
  assert.deepEqual(logic.groupLines(columns).lineOf, [0, 0, 1, 1, 2, 2]);
});

test("word mode and an empty page have no spans", () => {
  assert.deepEqual(logic.groupWords(page("un deux"), "word").spans, []);
  assert.deepEqual(logic.groupWords([], "phrase"),
    { lines: [], lineOf: [], spans: [], spanOf: [] });
});

test("highlight: the trail grows with the sweep, the previous phrase fades", () => {
  // Words start one second apart.
  const words = page("Oui. Le petit", "garçon dort.");
  const groups = logic.groupWords(words, "phrase");
  const at = (index, time) => logic.highlightAt(words, groups, index, time);
  const box = (x, y, w) => ({ x, y, w, h: 20, opacity: 1 });

  assert.deepEqual(at(1, 1.9), { sweep: box(150, 0, 20), bands: [box(150, 0, 20)] });
  assert.deepEqual(at(2, 2.9), { sweep: box(180, 0, 50), bands: [box(150, 0, 80)] });
  assert.deepEqual(at(3, 3.9),
    { sweep: box(100, 30, 60), bands: [box(150, 0, 80), box(100, 30, 60)] });

  // Start of a line: drawn from the left edge.
  assert.equal(at(3, 3).sweep.w, 0);
  // Mid-glide: between the two words, and the trail ends where the sweep does.
  const { sweep, bands: [trail] } = at(2, 2.05);
  assert.ok(sweep.x > 150 && sweep.x < 180);
  assert.ok(Math.abs(trail.x + trail.w - (sweep.x + sweep.w)) < 1e-9);
  // Start of a phrase: the previous one is still visible, more faintly.
  const [fading] = at(1, 1.175).bands;
  assert.deepEqual({ ...fading, opacity: 1 }, box(100, 0, 40));
  assert.ok(Math.abs(fading.opacity - 0.5) < 1e-9);

  const plain = logic.highlightAt(words, logic.groupWords(words, "word"), 2, 2.9);
  assert.deepEqual(plain, { sweep: box(180, 0, 50), bands: [] });
});

// ---------------------------------------------------------------- archive

test("archive size: whole numbers from 1 to 50", () => {
  const clamp = (value) => logic.clampPages(value, 20);
  assert.deepEqual([-3, 0, 1, 12.4, 50, 900].map(clamp), [1, 1, 1, 12, 50, 50]);
  for (const invalid of [NaN, Infinity, undefined, "9"]) assert.equal(clamp(invalid), 20);
});

test("archive progress: counts new pages, within the room that is left", () => {
  const reply = (saved, count) => ({ saved, count, max_pages: 50 });
  let progress = { saved: 0, target: 3 };
  progress = logic.archiveProgress(progress, reply(false, 20)); // resumed on the last page
  assert.deepEqual(progress, { saved: 0, target: 3 });
  progress = logic.archiveProgress(progress, reply(true, 21));
  assert.deepEqual(progress, { saved: 1, target: 3 });

  assert.deepEqual(logic.archiveProgress({ saved: 0, target: 50 }, reply(true, 21)),
    { saved: 1, target: 30 });
  assert.deepEqual(logic.archiveProgress({ saved: 4, target: 50 }, reply(true, 50)),
    { saved: 5, target: 5 });
});

test("archive result: how much was saved, and why it stopped", () => {
  assert.equal(logic.describeArchive(50), "Archived 50 pages.");
  assert.equal(logic.describeArchive(1), "Archived 1 page.");
  assert.equal(
    logic.describeArchive(7, { reason: "not-turned", message: "Press Play." }),
    "Archived 7 pages, then stopped: The page did not turn.",
  );
  assert.equal(logic.describeArchive(0, new Error("No text found on this page.")),
    "Nothing archived: No text found on this page.");
});

test("the offline player has the same highlight colors as the extension", () => {
  const styles = (file) => {
    const css = readFileSync(path.join(__dirname, file), "utf8");
    const start = css.indexOf("#marks.dark");
    const end = css.indexOf("}", css.indexOf(".dark #sweep"));
    assert.ok(start > 0 && end > start);
    return css.slice(start, end).replace(/\s+/g, " ");
  };
  assert.equal(styles("../server/offline.html"), styles("../extension/content.js"));
});
