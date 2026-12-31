// Page-independent logic of the player. Injected before content.js, and loaded
// by the tests in Node. Safe to inject repeatedly.
globalThis.pageReaderLogic = {
  DEFAULTS: {
    voice: "fr-FR-DeniseNeural", rate: "+0%", autoTurn: false,
    // Kindle's toolbar and footer, as fractions of the window height.
    cropTop: 0.08, cropBottom: 0.08,
    diagnostics: false,
    highlight: "phrase", tint: "amber",
    archivePages: 50,
  },
  MAX_CROP: 0.4,
  MAX_ARCHIVE_PAGES: 50, // the server's limit
  HIGHLIGHTS: { word: "Word", phrase: "Phrase", sentence: "Sentence" },
  TINTS: { amber: "Amber", sage: "Sage", rose: "Rose" },
  MAX_WORDS: { phrase: 8, sentence: 30 }, // longer spans are divided
  MIN_CLAUSE_WORDS: 3, // a comma sooner than this does not end a phrase
  GLIDE_SECONDS: 0.16,
  FADE_SECONDS: 0.35,

  /** A crop fraction in whole percent within the limits, or `fallback` if not a number. */
  clampCrop(value, fallback) {
    if (!Number.isFinite(value)) return fallback;
    return Math.round(Math.min(pageReaderLogic.MAX_CROP, Math.max(0, value)) * 100) / 100;
  },

  /** A number of pages to archive within the limits, or `fallback` if not a number. */
  clampPages(value, fallback) {
    if (!Number.isFinite(value)) return fallback;
    return Math.min(pageReaderLogic.MAX_ARCHIVE_PAGES, Math.max(1, Math.round(value)));
  },

  /** Settings from storage, with defaults for anything missing or invalid. */
  parseSettings(stored, voices, rates) {
    const { DEFAULTS, HIGHLIGHTS, TINTS, clampCrop, clampPages } = pageReaderLogic;
    const known = (options) => (value, fallback) =>
      typeof value === "string" && Object.hasOwn(options, value) ? value : fallback;
    const flag = (value, fallback) => (typeof value === "boolean" ? value : fallback);
    const parse = {
      voice: known(voices), rate: known(rates), autoTurn: flag,
      cropTop: clampCrop, cropBottom: clampCrop, diagnostics: flag,
      highlight: known(HIGHLIGHTS), tint: known(TINTS), archivePages: clampPages,
    };
    return Object.fromEntries(Object.entries(DEFAULTS).map(
      ([key, fallback]) => [key, parse[key](stored?.[key], fallback)],
    ));
  },

  /**
   * One line about the last page. `latency` is in ms, from the screenshot to the
   * start of playback; `stats` comes from the server; `turn` is how the last page
   * turn was made. Each may be missing.
   */
  describeRead({ latency, stats, turn } = {}) {
    const parts = [];
    if (latency !== undefined) parts.push(`${(latency / 1000).toFixed(2)} s`);
    if (stats) {
      const step = (ms) => (ms === null ? "cached" : `${ms} ms`);
      parts.push(stats.cache_hit
        ? "cache hit"
        : `cache miss (OCR ${step(stats.ocr_ms)}, speech ${step(stats.tts_ms)})`);
      const { aligned_count: aligned, word_count: total } = stats;
      const percent = total ? Math.floor((aligned / total) * 100) : 0;
      parts.push(`aligned ${aligned}/${total} (${percent}%)`);
    } else if (latency !== undefined) {
      parts.push("no server stats: restart the updated server");
    }
    if (turn) parts.push(`page turn: ${turn}`);
    return parts.join(" · ") || "No page read yet";
  },

  /**
   * Progress of an archive run after the server's `reply` to a page. `target` shrinks
   * if the archive has less room. A page that is already archived does not count.
   */
  archiveProgress({ saved, target }, reply) {
    const total = saved + (reply.saved ? 1 : 0);
    return { saved: total, target: Math.min(target, total + reply.max_pages - reply.count) };
  },

  /** The message after an archive run. `error` is what ended it early, if anything. */
  describeArchive(saved, error) {
    const pages = saved === 1 ? "1 page" : `${saved} pages`;
    if (!error) return `Archived ${pages}.`;
    const reason = error.reason === "not-turned" ? "The page did not turn." : error.message;
    return `${saved ? `Archived ${pages}, then stopped` : "Nothing archived"}: ${reason}`;
  },

  /** The action for a key press: "play", "next", "stop" or null. */
  shortcutFor(event) {
    // AltGr arrives as Ctrl+Alt on Windows, so excluding Ctrl keeps it for typing.
    if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return null;
    // `code` is the physical key: with Alt, `key` can be another character ("π").
    return { KeyP: "play", KeyN: "next", KeyS: "stop" }[event.code] ?? null;
  },

  /** Whether key presses in this element are typing. */
  isTextField(element) {
    if (!element) return false;
    if (element.isContentEditable) return true;
    const name = element.localName;
    if (name === "input") {
      return !["button", "checkbox", "color", "file", "image", "radio", "range",
        "reset", "submit"].includes(element.type);
    }
    return name === "textarea"
      || ["textbox", "searchbox", "combobox"].includes(element.getAttribute?.("role"));
  },

  /**
   * Fractions to crop from a screenshot of `area` (the visible part of the window,
   * smaller than the window while pinch-zoomed) to remove the toolbar and footer.
   */
  cropFor(area, windowHeight, { cropTop, cropBottom }) {
    const fraction = (pixels) => Math.min(0.9, Math.max(0, pixels / area.height));
    return {
      crop_top: fraction(windowHeight * cropTop - area.top),
      crop_bottom: fraction(area.top + area.height - windowHeight * (1 - cropBottom)),
    };
  },

  /** Whether a box lies in Kindle's toolbar or footer. False for a hidden element. */
  isInMargins({ top, height }, windowHeight, { cropTop, cropBottom }) {
    if (!height) return false;
    const middle = top + height / 2;
    return middle < windowHeight * cropTop || middle > windowHeight * (1 - cropBottom);
  },

  /**
   * Whether a page turn looks finished. Times are in ms; `sinceChange` is null if
   * the page has not changed yet.
   */
  isSettled({ elapsed, sinceChange, imagesLoaded }) {
    if (elapsed < 300) return false;
    if (elapsed >= 5000) return true; // the page never comes to rest: try anyway
    if (sinceChange === null) return elapsed >= 1200; // drawn without DOM changes
    return sinceChange >= 300 && imagesLoaded;
  },

  /** Index of the last word that has started at `time`, or -1. */
  wordAt(words, time) {
    let low = 0;
    let high = words.length;
    while (low < high) {
      const middle = (low + high) >> 1;
      if (words[middle].start <= time) low = middle + 1;
      else high = middle;
    }
    return low - 1;
  },

  /**
   * Group words ({text, x, y, w, h} in reading order) for the highlight.
   *
   * Returns `lines` ({top, height}), `spans` ({first, last, bands}) for the mode
   * "phrase" or "sentence" (none for "word"), and the index of each word's line
   * and span in `lineOf` and `spanOf`. A span has one band ({line, x, w}) per line.
   */
  groupWords(words, mode) {
    const { lines, lineOf } = pageReaderLogic.groupLines(words);
    const spans = [];
    const spanOf = [];
    const max = pageReaderLogic.MAX_WORDS[mode];
    if (!max) return { lines, lineOf, spans, spanOf };

    const breaks = pageReaderLogic.findBreaks(words, lines, lineOf);
    const addSpan = (first, last) => {
      const count = last - first + 1;
      if (count > max) {
        // Prefer a comma in the second half of what fits, else divide evenly.
        let end = first + max - 1;
        while (end >= first + max / 2 && !breaks[end]) end--;
        if (end < first + max / 2) end = first + Math.ceil(count / Math.ceil(count / max)) - 1;
        addSpan(first, end);
        addSpan(end + 1, last);
        return;
      }
      const bands = [];
      for (let i = first; i <= last; i++) {
        const { x, w } = words[i];
        const band = bands.at(-1);
        if (band?.line === lineOf[i]) band.w = Math.max(band.w, x + w - band.x);
        else bands.push({ line: lineOf[i], x, w });
        spanOf[i] = spans.length;
      }
      spans.push({ first, last, bands });
    };
    let first = 0;
    words.forEach((word, i) => {
      const isClause = mode === "phrase" && breaks[i] === "clause"
        && i - first + 1 >= pageReaderLogic.MIN_CLAUSE_WORDS;
      if (i === words.length - 1 || breaks[i] === "sentence" || isClause) {
        addSpan(first, i);
        first = i + 1;
      }
    });
    return { lines, lineOf, spans, spanOf };
  },

  /** Words are on one line while they move right and overlap it vertically. */
  groupLines(words) {
    const lines = [];
    const lineOf = [];
    let top;
    let bottom;
    words.forEach((word, i) => {
      const overlap = Math.min(bottom, word.y + word.h) - Math.max(top, word.y);
      if (i === 0 || word.x < words[i - 1].x
          || overlap < 0.3 * Math.min(word.h, bottom - top)) {
        lines.push([]);
        top = word.y;
        bottom = word.y + word.h;
      }
      top = Math.min(top, word.y);
      bottom = Math.max(bottom, word.y + word.h);
      lines.at(-1).push(word);
      lineOf.push(lines.length - 1);
    });
    return {
      lineOf,
      lines: lines.map((line) => {
        // A drop cap must not make the whole line as tall as itself.
        const limit = 1.6 * pageReaderLogic.median(line.map((word) => word.h));
        const usual = line.filter((word) => word.h <= limit);
        const lineTop = Math.min(...usual.map((word) => word.y));
        const lineBottom = Math.max(...usual.map((word) => word.y + word.h));
        return { top: lineTop, height: lineBottom - lineTop };
      }),
    };
  },

  /** What ends after each word: "sentence", "clause" or null. */
  findBreaks(words, lines, lineOf) {
    const gaps = lines.slice(1).map((line, i) => line.top - lines[i].top - lines[i].height);
    const usualGap = pageReaderLogic.median(gaps.filter((gap) => gap > 0));
    const isLargeGap = (line) => {
      const gap = gaps[line];
      const { height } = lines[line];
      return gap > 3 * height || (gap > 0.8 * height && gap > 1.6 * usualGap);
    };
    // Marks that belong to the text before them, as in "Quoi ? »".
    const isTrailing = (text) => /^["'’”»)\].!?…,;:]+$/.test(text);

    let ending = null;
    return words.map(({ text }, i) => {
      const core = text.replace(/["'’”»)\]]+$/, "");
      const isAbbreviation = /^[^\p{L}]*(?:\p{L}|Mr|Mrs|Ms|Dr|Nr|St)\.$/u.test(core);
      let own = null;
      if (/[.!?…]$/.test(core) && !isAbbreviation) own = "sentence";
      else if (/[,;:–—]$/.test(core)) own = "clause";
      ending = own ?? (isTrailing(text) ? ending : null);

      const next = words[i + 1];
      if (!next) return ending;
      if (lineOf[i + 1] !== lineOf[i] && isLargeGap(lineOf[i])) return "sentence";
      if (isTrailing(next.text)) return null;
      // "Quoi ? dit-il", "etc. et": the sentence goes on.
      const goesOn = /^[^\p{L}\p{N}]*\p{Ll}/u.test(next.text);
      return ending === "sentence" && goesOn ? "clause" : ending;
    });
  },

  /** The lower median, or 0 for an empty list. */
  median(values) {
    return [...values].sort((a, b) => a - b)[(values.length - 1) >> 1] ?? 0;
  },

  /**
   * The highlight at `time`, when `words[index]` is spoken: `sweep`, the box on the
   * current word, and `bands`, the marker trail from the start of the span up to the
   * sweep, plus the previous span fading out. Boxes are {x, y, w, h, opacity}.
   */
  highlightAt(words, { lines, lineOf, spans, spanOf }, index, time) {
    const { GLIDE_SECONDS, FADE_SECONDS } = pageReaderLogic;
    const word = words[index];
    const line = lineOf[index];
    const box = (lineIndex, x, w, opacity = 1) =>
      ({ x, y: lines[lineIndex].top, w, h: lines[lineIndex].height, opacity });

    // Glide from the previous word. At a line start, draw the word from its left edge.
    const from = lineOf[index - 1] === line ? words[index - 1] : { x: word.x, w: 0 };
    const next = words[index + 1];
    const duration = Math.min(GLIDE_SECONDS, next ? 0.6 * (next.start - word.start) : Infinity);
    const progress = duration > 0 ? Math.min(1, (time - word.start) / duration) : 1;
    const eased = 1 - (1 - progress) ** 3;
    const left = from.x + (word.x - from.x) * eased;
    const right = from.x + from.w + (word.x + word.w - from.x - from.w) * eased;
    const sweep = box(line, left, right - left);

    const bands = [];
    const span = spans[spanOf[index]];
    if (span) {
      const fade = 1 - (time - words[span.first].start) / FADE_SECONDS;
      const previous = spans[spanOf[index] - 1];
      if (previous && fade > 0) {
        for (const band of previous.bands) bands.push(box(band.line, band.x, band.w, fade));
      }
      for (const band of span.bands) {
        if (band.line > line) break;
        const w = band.line < line ? band.w : right - band.x;
        if (w > 0) bands.push(box(band.line, band.x, w));
      }
    }
    return { sweep, bands };
  },
};
