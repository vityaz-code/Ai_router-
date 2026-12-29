// Page-independent logic of the player. Injected before content.js, and loaded
// by the tests in Node. Safe to inject repeatedly.
globalThis.pageReaderLogic = {
  DEFAULTS: {
    voice: "fr-FR-DeniseNeural", rate: "+0%", autoTurn: false,
    // Kindle's toolbar and footer, as fractions of the window height.
    cropTop: 0.08, cropBottom: 0.08,
  },
  MAX_CROP: 0.4,

  /** Settings from storage, with defaults for anything missing or invalid. */
  parseSettings(stored, voices, rates) {
    const { DEFAULTS, MAX_CROP } = pageReaderLogic;
    const validCrop = (value) => Number.isFinite(value) && value >= 0 && value <= MAX_CROP;
    const valid = {
      voice: (value) => Object.hasOwn(voices, value),
      rate: (value) => Object.hasOwn(rates, value),
      autoTurn: (value) => typeof value === "boolean",
      cropTop: validCrop,
      cropBottom: validCrop,
    };
    return Object.fromEntries(Object.entries(DEFAULTS).map(([key, fallback]) => {
      const value = stored?.[key];
      return [key, value !== undefined && valid[key](value) ? value : fallback];
    }));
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
};
