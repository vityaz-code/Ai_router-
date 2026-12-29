// Injected by background.js on each toolbar click: the first click builds the
// player, later clicks show or hide it.
(() => {
  if (window.__pageReader) {
    window.__pageReader.toggle();
    return;
  }

  const HOST_ID = "page-reader-host";
  const VOICES = {
    "fr-FR-DeniseNeural": "FR · Denise",
    "fr-FR-HenriNeural": "FR · Henri",
    "de-DE-KatjaNeural": "DE · Katja",
    "de-DE-ConradNeural": "DE · Conrad",
    "en-US-AriaNeural": "EN · Aria",
    "en-GB-RyanNeural": "EN · Ryan",
  };
  const RATES = {
    "-25%": "0.75×", "-10%": "0.9×", "+0%": "1×",
    "+15%": "1.15×", "+25%": "1.25×", "+50%": "1.5×",
  };
  const NEXT_PAGE_SELECTOR = "#kr-chevron-right, .kr-chevron-container-right";
  const CHEVRON_SELECTOR = "[id^='kr-chevron'], [class*='kr-chevron']";
  const PAGE_KEYS = ["ArrowLeft", "ArrowRight", "PageUp", "PageDown"];
  // Kindle's toolbar and footer, as fractions of the window height.
  const CROP_TOP = 0.08;
  const CROP_BOTTOM = 0.08;
  const PAGE_TURN_MS = 1200;
  const GLIDE_SECONDS = 0.09;

  // ------------------------------------------------------------ interface

  document.getElementById(HOST_ID)?.remove(); // left over from an extension reload
  const host = document.createElement("div");
  host.id = HOST_ID;
  host.style.cssText =
    "all:initial;position:fixed;inset:0;z-index:2147483647;pointer-events:none";
  const root = host.attachShadow({ mode: "closed" });
  root.innerHTML = `
    <style>
      #mark {
        position: absolute; left: 0; top: 0; display: none; pointer-events: none;
        background: rgba(255, 196, 0, .38); border-radius: 4px;
        will-change: transform, width, height;
      }
      #player {
        position: absolute; right: 20px; bottom: 20px; pointer-events: auto;
        display: flex; align-items: center; gap: 6px; padding: 8px 10px;
        font: 13px system-ui, sans-serif; color: #fff; background: #1f2328;
        border-radius: 12px; box-shadow: 0 4px 18px rgba(0, 0, 0, .35);
      }
      button, select {
        font: inherit; color: inherit; background: #343a41; border: 0;
        border-radius: 7px; height: 30px; padding: 0 8px; cursor: pointer;
      }
      button { min-width: 34px; }
      button:disabled, select:disabled { opacity: .5; cursor: default; }
      :focus-visible { outline: 2px solid #ffc400; }
      #status { max-width: 260px; }
      #status:empty { display: none; }
    </style>
    <div id="mark"></div>
    <div id="player">
      <button id="play" aria-label="Play">▶</button>
      <button id="next" aria-label="Next page">⏭</button>
      <select id="voice" aria-label="Voice"></select>
      <select id="rate" aria-label="Rate"></select>
      <span id="status" role="status"></span>
    </div>`;

  const $ = (id) => root.getElementById(id);
  const mark = $("mark");
  const player = $("player");
  const playButton = $("play");
  const nextButton = $("next");
  const voiceSelect = $("voice");
  const rateSelect = $("rate");
  for (const [value, label] of Object.entries(VOICES)) voiceSelect.add(new Option(label, value));
  for (const [value, label] of Object.entries(RATES)) rateSelect.add(new Option(label, value));
  rateSelect.value = "+0%";

  // Keep Kindle from reacting to clicks and keys meant for the player.
  for (const type of [
    "pointerdown", "pointerup", "mousedown", "mouseup", "click", "dblclick",
    "touchstart", "touchend", "keydown", "keyup", "wheel",
  ]) {
    player.addEventListener(type, (event) => event.stopPropagation());
  }

  // ------------------------------------------------------------ audio

  /**
   * The parts of HTMLAudioElement used here, built on Web Audio. An <audio>
   * element is subject to the page's Content Security Policy, which can block
   * blob: and data: sources; Web Audio loads no URL.
   */
  class PagePlayer extends EventTarget {
    #context = null;
    #buffer = null;
    #source = null;
    #startedAt = 0; // context time that corresponds to position 0
    #position = 0; // position while not playing

    get paused() { return !this.#source; }
    get ended() { return this.paused && !!this.#buffer && this.#position >= this.#buffer.duration; }

    get currentTime() {
      if (!this.#source) return this.#position;
      const heard = this.#context.currentTime - (this.#context.outputLatency || 0);
      return Math.min(this.#buffer.duration, Math.max(this.#position, heard - this.#startedAt));
    }

    async load(bytes) {
      this.unload();
      this.#context ??= new AudioContext();
      this.#buffer = await this.#context.decodeAudioData(bytes.buffer);
    }

    unload() {
      this.pause();
      this.#buffer = null;
      this.#position = 0;
    }

    play(from = this.#position) {
      if (!this.#buffer || this.#source) return;
      this.#context.resume();
      const source = this.#context.createBufferSource();
      source.buffer = this.#buffer;
      source.connect(this.#context.destination);
      source.onended = () => {
        if (this.#source !== source) return; // stopped by pause()
        this.#source = null;
        this.#position = this.#buffer.duration;
        this.dispatchEvent(new Event("pause"));
        this.dispatchEvent(new Event("ended"));
      };
      this.#position = from;
      this.#startedAt = this.#context.currentTime - from;
      this.#source = source;
      source.start(0, from);
      this.dispatchEvent(new Event("play"));
    }

    pause() {
      if (!this.#source) return;
      this.#position = this.currentTime;
      const source = this.#source;
      this.#source = null;
      source.stop();
      this.dispatchEvent(new Event("pause"));
    }
  }

  // ------------------------------------------------------------ state

  const audio = new PagePlayer();
  let words = []; // boxes in CSS pixels of the window, sorted by start time
  let anchor = null; // page element the boxes move with, and where it was
  let pageText = ""; // text of the last page read, to notice a failed page turn
  let current = -1;
  let frame = 0;
  let busy = false;
  let generation = 0; // bumped to discard results that are no longer wanted

  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  const nextFrame = () => new Promise(requestAnimationFrame);
  const setStatus = (text) => { $("status").textContent = text; };

  function setBusy(value) {
    busy = value;
    for (const control of [playButton, nextButton, voiceSelect, rateSelect]) {
      control.disabled = value;
    }
  }

  function showPlaying(playing) {
    playButton.textContent = playing ? "⏸" : "▶";
    playButton.setAttribute("aria-label", playing ? "Pause" : "Play");
  }

  /** Forget the loaded page: its audio and boxes no longer match the screen. */
  function unload() {
    generation++;
    audio.unload();
    words = [];
    anchor = null;
    current = -1;
    mark.style.display = "none";
  }

  // ------------------------------------------------------------ loading

  /**
   * The part of the window that a screenshot shows, in CSS pixels. Differs from
   * the whole window only while the page is pinch-zoomed. innerWidth is used
   * because, unlike visualViewport.width, it includes scrollbars, as screenshots do.
   */
  function visibleArea() {
    const { scale = 1, offsetLeft = 0, offsetTop = 0 } = window.visualViewport ?? {};
    return {
      left: offsetLeft, top: offsetTop,
      width: window.innerWidth / scale, height: window.innerHeight / scale,
    };
  }

  /** Crop fractions of the screenshot that remove only the toolbar and footer. */
  function cropFor(area) {
    const fraction = (pixels) => Math.min(0.9, Math.max(0, pixels / area.height));
    const footer = window.innerHeight * (1 - CROP_BOTTOM);
    return {
      crop_top: fraction(window.innerHeight * CROP_TOP - area.top),
      crop_bottom: fraction(area.top + area.height - footer),
    };
  }

  function findAnchor(area) {
    const element = document.elementFromPoint(
      area.left + area.width / 2, area.top + area.height / 2,
    );
    if (!element) return null;
    const { left, top } = element.getBoundingClientRect();
    return { element, left, top };
  }

  async function requestPage() {
    // Keep the player and the highlight out of the screenshot.
    host.style.visibility = "hidden";
    await nextFrame();
    await nextFrame();
    const area = visibleArea();
    const foundAnchor = findAnchor(area);
    try {
      const reply = await chrome.runtime.sendMessage({
        type: "read-page",
        voice: voiceSelect.value,
        rate: rateSelect.value,
        ...cropFor(area),
      });
      if (!reply?.ok) throw new Error(reply?.error ?? "No reply from the extension.");
      return { data: reply.data, area, foundAnchor };
    } finally {
      host.style.visibility = "";
    }
  }

  /** Read the visible page. `resumeAt` is the word index to start from. */
  async function readPage({ turnFirst = false, resumeAt = 0 } = {}) {
    if (busy) return;
    unload();
    const mine = generation;
    setBusy(true);
    try {
      if (turnFirst) {
        setStatus("Turning page…");
        turnPage();
        await sleep(PAGE_TURN_MS);
        if (mine !== generation) return;
      }
      setStatus("Reading page…");
      const { data, area, foundAnchor } = await requestPage();
      if (mine !== generation) return;

      const text = data.words.map((word) => word.text).join(" ");
      if (turnFirst && text === pageText) {
        setStatus("The page did not turn. Turn it yourself, then press Play.");
        return;
      }
      pageText = text;
      const bytes = Uint8Array.from(atob(data.audio_base64), (c) => c.charCodeAt(0));
      await audio.load(bytes);
      if (mine !== generation) {
        audio.unload();
        return;
      }
      // Screenshot pixels per CSS pixel: display scale x browser zoom x pinch zoom.
      const scale = data.imageWidth / area.width;
      words = data.words.map((word) => ({
        x: area.left + word.x / scale, y: area.top + word.y / scale,
        w: word.w / scale, h: word.h / scale,
        start: word.start,
      }));
      anchor = foundAnchor;
      audio.play(words[resumeAt]?.start ?? 0);
      setStatus("");
    } catch (error) {
      if (mine === generation) setStatus(error.message);
    } finally {
      setBusy(false);
      if (mine !== generation) setStatus("");
    }
  }

  function turnPage() {
    const button = document.querySelector(NEXT_PAGE_SELECTOR);
    if (button) {
      button.click();
      return;
    }
    const init = {
      key: "ArrowRight", code: "ArrowRight", keyCode: 39, which: 39,
      bubbles: true, cancelable: true,
    };
    document.body.dispatchEvent(new KeyboardEvent("keydown", init));
    document.body.dispatchEvent(new KeyboardEvent("keyup", init));
  }

  // ------------------------------------------------------------ highlight

  /** Index of the last word that has started at `time`, or -1. */
  function wordAt(time) {
    let low = 0;
    let high = words.length;
    while (low < high) {
      const middle = (low + high) >> 1;
      if (words[middle].start <= time) low = middle + 1;
      else high = middle;
    }
    return low - 1;
  }

  /** Offset from window coordinates at capture time to the overlay's own. */
  function overlayOffset() {
    // The overlay is not at 0,0 if the page transforms its root element.
    const origin = host.getBoundingClientRect();
    let x = -origin.left;
    let y = -origin.top;
    if (anchor?.element.isConnected) {
      // Follow the page when it, or a container inside it, scrolls or moves.
      const now = anchor.element.getBoundingClientRect();
      x += now.left - anchor.left;
      y += now.top - anchor.top;
    }
    return { x, y };
  }

  function draw() {
    const time = audio.currentTime;
    current = wordAt(time);
    const word = words[current];
    if (!word) {
      mark.style.display = "none";
      return;
    }
    // Glide from the previous word on the same line; jump between lines.
    const before = words[current - 1];
    const sameLine =
      before && before.x < word.x && Math.abs(before.y - word.y) < Math.max(before.h, word.h);
    const from = sameLine ? before : word;
    const progress = Math.min(1, (time - word.start) / GLIDE_SECONDS);
    const mix = (key) => from[key] + (word[key] - from[key]) * progress;
    const pad = 2;
    const offset = overlayOffset();
    mark.style.display = "block";
    mark.style.transform =
      `translate(${mix("x") + offset.x - pad}px, ${mix("y") + offset.y - pad}px)`;
    mark.style.width = `${mix("w") + 2 * pad}px`;
    mark.style.height = `${mix("h") + 2 * pad}px`;
  }

  function tick() {
    draw();
    frame = requestAnimationFrame(tick);
  }

  // ------------------------------------------------------------ events

  audio.addEventListener("play", () => {
    showPlaying(true);
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(tick);
  });
  audio.addEventListener("pause", () => {
    showPlaying(false);
    cancelAnimationFrame(frame);
  });
  audio.addEventListener("ended", () => {
    mark.style.display = "none";
  });

  playButton.addEventListener("click", () => {
    if (!audio.paused) audio.pause();
    else if (words.length && !audio.ended) audio.play();
    else readPage();
  });
  nextButton.addEventListener("click", () => readPage({ turnFirst: true }));

  function settingChanged() {
    chrome.storage.local.set({ voice: voiceSelect.value, rate: rateSelect.value });
    if (!words.length || audio.ended) return;
    // Playing: continue from the same word. Paused: the next Play reads the page anew.
    if (audio.paused) unload();
    else readPage({ resumeAt: current });
  }
  voiceSelect.addEventListener("change", settingChanged);
  rateSelect.addEventListener("change", settingChanged);

  // Manual page turns and resizes make the boxes wrong. isTrusted excludes our
  // own synthetic page turn.
  window.addEventListener("resize", unload);
  window.addEventListener("scroll", () => {
    if (words.length && audio.paused && !audio.ended) draw();
  }, { capture: true, passive: true });
  window.addEventListener("keydown", (event) => {
    if (event.isTrusted && PAGE_KEYS.includes(event.key) && event.target !== host) unload();
  }, true);
  window.addEventListener("click", (event) => {
    if (event.isTrusted && event.target.closest?.(CHEVRON_SELECTOR)) unload();
  }, true);

  chrome.runtime.onMessage.addListener((message) => {
    if (message.type === "captured") host.style.visibility = "";
  });

  chrome.storage.local.get(["voice", "rate"]).then(({ voice, rate }) => {
    if (voice in VOICES) voiceSelect.value = voice;
    if (rate in RATES) rateSelect.value = rate;
  });

  window.__pageReader = {
    toggle() {
      const hide = host.style.display !== "none";
      if (hide) unload();
      host.style.display = hide ? "none" : "";
    },
  };
  document.documentElement.append(host);
})();
