// Injected by background.js on each toolbar click: the first click builds the
// player, later clicks show or hide it.
(() => {
  if (window.__pageReader) {
    window.__pageReader.toggle();
    return;
  }

  const logic = globalThis.pageReaderLogic;
  const HOST_ID = "page-reader-host";
  const DISPOSE_EVENT = "page-reader-dispose";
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
  const SETTLE_POLL_MS = 100;
  // A page can load slowly after the turn: look again before giving up.
  const TURN_ATTEMPTS = 4;
  const TURN_RETRY_MS = 1000;
  // Pause before each page turn of an archive run. Chrome allows two screenshots
  // per second, and there is no reason to rush Kindle.
  const ARCHIVE_DELAY_MS = 700;
  const OFFLINE_URL = "http://127.0.0.1:8000/offline";

  // ------------------------------------------------------------ interface

  // After an extension reload, the previous copy of this script still runs, in a
  // JavaScript world of its own. The page's DOM is the only way to reach it.
  const previous = document.getElementById(HOST_ID);
  previous?.dispatchEvent(new Event(DISPOSE_EVENT));
  previous?.remove();
  const host = document.createElement("div");
  host.id = HOST_ID;
  // Not fixed and without z-index: either would isolate the highlight from the page
  // and turn off its blending. The layers inside are fixed instead.
  host.style.cssText = "all:initial;position:absolute;left:0;top:0";
  const root = host.attachShadow({ mode: "closed" });
  root.innerHTML = `
    <style>
      /* A layer of its own, so that it blends with the page and not with the player. */
      #marks {
        position: fixed; inset: 0; z-index: 2147483647; overflow: hidden;
        pointer-events: none; mix-blend-mode: multiply;
      }
      #marks.dark { mix-blend-mode: screen; }
      #marks.amber { --ink: 255 200 40; }
      #marks.sage { --ink: 140 205 130; }
      #marks.rose { --ink: 255 135 165; }
      #marks div {
        position: absolute; left: 0; top: 0; will-change: transform, width;
        background: linear-gradient(
          transparent, rgb(var(--ink) / var(--strength)) 22% 78%, transparent
        );
      }
      .band { --strength: .42; border-radius: 6px; }
      #sweep { --strength: .7; border-radius: 5px; }
      /* Weaker, so that light text keeps its contrast. */
      .dark .band { --strength: .26; }
      .dark #sweep { --strength: .32; }
      #player {
        position: fixed; right: 20px; bottom: 20px; z-index: 2147483647;
        padding: 8px 10px; max-width: calc(100% - 60px);
        font: 13px system-ui, sans-serif; color: #fff; background: #1f2328;
        border-radius: 12px; box-shadow: 0 4px 18px rgba(0, 0, 0, .35);
      }
      .row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
      button, select {
        font: inherit; color: inherit; background: #343a41; border: 0;
        border-radius: 7px; height: 30px; padding: 0 8px; cursor: pointer;
      }
      button { min-width: 34px; }
      button:disabled, select:disabled { opacity: .5; cursor: default; }
      :focus-visible { outline: 2px solid #ffc400; }
      label { display: flex; align-items: center; gap: 4px; cursor: pointer; }
      input { margin: 0; accent-color: #ffc400; }
      input[type=number] {
        width: 44px; height: 30px; box-sizing: border-box; padding: 0 4px;
        font: inherit; color: inherit; background: #343a41; border: 0; border-radius: 7px;
      }
      [hidden] { display: none !important; }
      #diagnosticsText { margin-top: 6px; font-size: 12px; opacity: .8; }
      #status { max-width: 260px; }
      #status:empty { display: none; }
      a { color: #ffc400; }
    </style>
    <div id="marks" hidden><div id="sweep"></div></div>
    <div id="player"><div class="row">
      <button id="play" aria-label="Play" title="Alt+P">▶</button>
      <button id="next" aria-label="Next page" title="Alt+N">⏭</button>
      <select id="voice" aria-label="Voice"></select>
      <select id="rate" aria-label="Rate"></select>
      <label title="Turn the page and keep reading"><input id="auto" type="checkbox">Auto</label>
      <button id="settings" aria-label="Settings" aria-expanded="false">⚙</button>
      <span id="panel" class="row" hidden>
        <label title="Toolbar height to ignore, % of the window">Top
          <input id="cropTop" type="number" min="0" max="40" step="1"></label>
        <label title="Footer height to ignore, % of the window">Bottom
          <input id="cropBottom" type="number" min="0" max="40" step="1"></label>
        <button id="resetMargins" aria-label="Reset margins" title="Reset margins">↺</button>
        <select id="highlight" aria-label="Highlight" title="Highlight"></select>
        <select id="tint" aria-label="Highlight color" title="Highlight color"></select>
        <label title="Show timing, cache and alignment of the last page">
          <input id="diagnostics" type="checkbox">Diagnostics</label>
        <label title="Save this page and the following ones for the offline player">Archive
          <input id="archivePages" type="number" min="1" max="50" step="1"> pages</label>
        <label title="Delete the pages archived before">
          <input id="archiveReplace" type="checkbox">Replace old</label>
        <button id="archive">Start</button>
      </span>
      <span id="status" role="status"></span>
    </div><div id="diagnosticsText" hidden></div></div>`;

  const $ = (id) => root.getElementById(id);
  const marks = $("marks");
  const sweep = $("sweep");
  const player = $("player");
  const playButton = $("play");
  const nextButton = $("next");
  const voiceSelect = $("voice");
  const rateSelect = $("rate");
  const autoBox = $("auto");
  const highlightSelect = $("highlight");
  const tintSelect = $("tint");
  const diagnosticsBox = $("diagnostics");
  const archiveInput = $("archivePages");
  const archiveButton = $("archive");
  const cropInputs = { cropTop: $("cropTop"), cropBottom: $("cropBottom") };
  for (const [select, options] of [
    [voiceSelect, VOICES], [rateSelect, RATES],
    [highlightSelect, logic.HIGHLIGHTS], [tintSelect, logic.TINTS],
  ]) {
    for (const [value, label] of Object.entries(options)) select.add(new Option(label, value));
  }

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

    decode(bytes) {
      this.#context ??= new AudioContext();
      return this.#context.decodeAudioData(bytes.buffer);
    }

    load(buffer) {
      this.unload();
      this.#buffer = buffer;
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

    close() {
      this.unload();
      this.#context?.close();
      this.#context = null;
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
  let settings = logic.DEFAULTS;
  let words = []; // boxes in CSS pixels of the window, sorted by start time
  let groups = null; // lines and spans of `words`, see logic.groupWords
  let bands = []; // elements of the marker trail, reused between frames
  let anchor = null; // page element the boxes move with, and where it was
  let pageText = ""; // text of the last page read, to notice a failed page turn
  let current = -1;
  let frame = 0;
  let busy = false; // turning or reading in a page
  let generation = 0; // bumped to discard results that are no longer wanted
  let lastRead = {}; // for the diagnostics line, see logic.describeRead
  const waits = new Set(); // functions that end a pending sleep() or nextFrame() now
  const lifetime = new AbortController(); // removes the listeners on the page

  /** `schedule` starts a timer that calls its argument; `cancel` stops that timer. */
  function wait(schedule, cancel) {
    return new Promise((resolve) => {
      const finish = () => {
        cancel(timer);
        waits.delete(finish);
        resolve();
      };
      const timer = schedule(finish);
      waits.add(finish);
    });
  }
  const sleep = (ms) => wait((done) => setTimeout(done, ms), clearTimeout);
  const nextFrame = () => wait(requestAnimationFrame, cancelAnimationFrame);
  const setStatus = (...content) => $("status").replaceChildren(...content);

  function setBusy(value) {
    busy = value;
    for (const control of [nextButton, voiceSelect, rateSelect, archiveButton]) {
      control.disabled = value;
    }
    showPlayButton();
  }

  function showPlayButton() {
    const [icon, label] = busy ? ["⏹", "Stop"] : audio.paused ? ["▶", "Play"] : ["⏸", "Pause"];
    playButton.textContent = icon;
    playButton.setAttribute("aria-label", label);
  }

  /**
   * Stop, and forget the loaded page and any page being loaded. Also ends
   * auto-advance, which only continues from a page that played to its end.
   */
  function unload() {
    generation++;
    // Ended early rather than dropped, so that the waiting code runs its cleanup.
    for (const finish of [...waits]) finish();
    audio.unload();
    words = [];
    groups = null;
    anchor = null;
    current = -1;
    marks.hidden = true;
    for (const band of bands) band.remove();
    bands = [];
    host.style.visibility = "";
    setStatus("");
    setBusy(false);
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

  function findAnchor(area) {
    const element = document.elementFromPoint(
      area.left + area.width / 2, area.top + area.height / 2,
    );
    if (!element) return null;
    const { left, top } = element.getBoundingClientRect();
    return { element, left, top };
  }

  /**
   * Send a screenshot to the server, to be read or, with `archive`, to be saved.
   * Returns null if `mine` was cancelled before the screenshot.
   */
  async function requestPage(mine, archive) {
    // Keep the player and the highlight out of the screenshot.
    host.style.visibility = "hidden";
    await nextFrame();
    await nextFrame();
    if (mine !== generation) return null;
    const startedAt = performance.now();
    const area = visibleArea();
    const foundAnchor = findAnchor(area);
    try {
      // Undefined once the extension has been reloaded or removed.
      if (!chrome.runtime?.id) {
        throw new Error("The extension was reloaded. Click its toolbar icon.");
      }
      const reply = await chrome.runtime.sendMessage({
        type: "read-page",
        id: mine,
        voice: settings.voice,
        rate: settings.rate,
        ...logic.cropFor(area, window.innerHeight, settings),
        archive,
      });
      if (!reply?.ok) {
        const error = new Error(reply?.error ?? "No reply from the extension.");
        error.reason = reply?.reason;
        throw error;
      }
      return { data: reply.data, area, foundAnchor, startedAt };
    } finally {
      if (mine === generation) host.style.visibility = "";
    }
  }

  /** Read the visible page. `resumeAt` is the word index to start from. */
  async function readPage({ turnFirst = false, resumeAt = 0 } = {}) {
    if (busy) return;
    unload();
    const mine = generation; // unload() changes it, which cancels this call
    setBusy(true);
    try {
      if (turnFirst) {
        setStatus("Turning page…");
        await turnPage(mine);
        if (mine !== generation) return;
      }
      setStatus("Reading page…");
      const isNew = (data) => textOf(data) !== pageText;
      const page = turnFirst ? await requestNewPage(mine, isNew) : await requestPage(mine);
      if (mine !== generation) return;

      const { data, area, foundAnchor, startedAt } = page;
      const bytes = Uint8Array.from(atob(data.audio_base64), (c) => c.charCodeAt(0));
      const buffer = await audio.decode(bytes);
      if (mine !== generation) return;

      pageText = textOf(data);
      // Screenshot pixels per CSS pixel: display scale x browser zoom x pinch zoom.
      const scale = data.imageWidth / area.width;
      words = data.words.map((word) => ({
        x: area.left + word.x / scale, y: area.top + word.y / scale,
        w: word.w / scale, h: word.h / scale,
        text: word.text, start: word.start,
      }));
      groups = logic.groupWords(words, settings.highlight);
      marks.classList.toggle("dark", data.dark);
      anchor = foundAnchor;
      audio.load(buffer);
      audio.play(words[resumeAt]?.start ?? 0);
      setStatus("");
      showDiagnostics({ latency: performance.now() - startedAt, stats: data.stats });
    } catch (error) {
      if (mine === generation) setStatus(error.message);
    } finally {
      if (mine === generation) setBusy(false);
    }
  }

  const textOf = (data) => data.words.map((word) => word.text).join(" ");

  /** Save this page and the following ones on the server, for the offline player. */
  async function archivePages() {
    if (busy) return;
    unload();
    const mine = generation;
    setBusy(true);
    let progress = { saved: 0, target: settings.archivePages };
    let failure = null;
    const showProgress = () =>
      setStatus(`Archiving ${progress.saved + 1}/${progress.target}…`);
    try {
      const book = document.title.slice(0, 300);
      showProgress();
      let page = await requestPage(mine, { reset: $("archiveReplace").checked, book });
      while (mine === generation) {
        $("archiveReplace").checked = false; // the next run must not delete this one
        progress = logic.archiveProgress(progress, page.data);
        if (progress.saved >= progress.target) break;
        showProgress();
        await sleep(ARCHIVE_DELAY_MS);
        if (mine !== generation) return;
        await turnPage(mine);
        if (mine !== generation) return;
        page = await requestNewPage(mine, (data) => data.saved, { book });
      }
    } catch (error) {
      failure = error;
    }
    if (mine !== generation) return;
    const link = document.createElement("a");
    Object.assign(link, { href: OFFLINE_URL, textContent: OFFLINE_URL, target: "_blank" });
    setStatus(`${logic.describeArchive(progress.saved, failure)} Listen at `, link);
    setBusy(false);
  }

  /** Request the page after a turn. Fails if `isNew` rejects the server's answer. */
  async function requestNewPage(mine, isNew, archive) {
    let attempt = 1;
    while (true) {
      try {
        const page = await requestPage(mine, archive);
        if (mine !== generation || isNew(page.data)) return page;
        if (attempt === TURN_ATTEMPTS) {
          const error = new Error("The page did not turn. Turn it yourself, then press Play.");
          error.reason = "not-turned";
          throw error;
        }
      } catch (error) {
        // Another tab is in front: wait for this one, for as long as it takes.
        if (error.reason === "tab-hidden") attempt--;
        // No text can mean that the new page is not drawn yet.
        else if (error.reason !== "no-text" || attempt === TURN_ATTEMPTS) throw error;
      }
      attempt++;
      await sleep(TURN_RETRY_MS);
      if (mine !== generation) return null;
    }
  }

  /** Turn the page and wait until it has stopped changing. */
  async function turnPage(mine) {
    let changedAt = null;
    const observer = new MutationObserver((records) => {
      if (records.some((record) => record.target !== host)) changedAt = performance.now();
    });
    observer.observe(document.documentElement, {
      subtree: true, childList: true, attributes: true, characterData: true,
    });
    try {
      const turnedAt = performance.now();
      showDiagnostics({ turn: pressNextPage() });
      let settled = false;
      while (!settled && mine === generation) {
        await sleep(SETTLE_POLL_MS);
        const now = performance.now();
        settled = logic.isSettled({
          elapsed: now - turnedAt,
          sinceChange: changedAt === null ? null : now - changedAt,
          imagesLoaded: visibleImagesLoaded(),
        });
      }
    } finally {
      observer.disconnect();
    }
  }

  function visibleImagesLoaded() {
    return [...document.images].every((image) => {
      if (image.complete) return true;
      const { top, bottom } = image.getBoundingClientRect();
      return bottom <= 0 || top >= window.innerHeight; // lazy images may never load
    });
  }

  const isInMargins = (element) =>
    logic.isInMargins(element.getBoundingClientRect(), window.innerHeight, settings);

  /** Returns how it was done, for the diagnostics line. */
  function pressNextPage() {
    const button = [...document.querySelectorAll(NEXT_PAGE_SELECTOR)]
      .find((element) => !isInMargins(element));
    if (button) {
      button.click();
      return "button";
    }
    const init = {
      key: "ArrowRight", code: "ArrowRight", keyCode: 39, which: 39,
      bubbles: true, cancelable: true,
    };
    document.body.dispatchEvent(new KeyboardEvent("keydown", init));
    document.body.dispatchEvent(new KeyboardEvent("keyup", init));
    return "arrow key (no button found)";
  }

  // ------------------------------------------------------------ highlight

  /** Offset from window coordinates at capture time to the overlay's own. */
  function overlayOffset() {
    // The overlay is not at 0,0 if the page transforms its root element.
    const origin = marks.getBoundingClientRect();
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
    current = logic.wordAt(words, time);
    marks.hidden = current < 0;
    if (marks.hidden) return;
    const highlight = logic.highlightAt(words, groups, current, time);
    const offset = overlayOffset();
    place(sweep, highlight.sweep, offset);
    while (bands.length < highlight.bands.length) {
      const band = document.createElement("div");
      band.className = "band";
      sweep.before(band);
      bands.push(band);
    }
    bands.forEach((band, i) => {
      band.hidden = i >= highlight.bands.length;
      if (!band.hidden) place(band, highlight.bands[i], offset);
    });
  }

  function place(element, box, offset) {
    const padX = 3;
    const padY = box.h * 0.2; // room for the soft edges above and below the letters
    element.style.transform =
      `translate(${box.x + offset.x - padX}px, ${box.y + offset.y - padY}px)`;
    element.style.width = `${box.w + 2 * padX}px`;
    element.style.height = `${box.h + 2 * padY}px`;
    element.style.opacity = box.opacity;
  }

  /** Update the highlight outside of playback, when nothing else redraws it. */
  function redrawPaused() {
    if (words.length && audio.paused && !audio.ended) draw();
  }

  function tick() {
    draw();
    frame = requestAnimationFrame(tick);
  }

  // ------------------------------------------------------------ events

  audio.addEventListener("play", () => {
    showPlayButton();
    cancelAnimationFrame(frame);
    frame = requestAnimationFrame(tick);
  });
  audio.addEventListener("pause", () => {
    showPlayButton();
    cancelAnimationFrame(frame);
  });
  // Fires only when the page played to its end, not on pause or stop.
  audio.addEventListener("ended", () => {
    marks.hidden = true;
    if (settings.autoTurn) actions.next();
  });

  const actions = {
    play() {
      if (busy) unload();
      else if (!audio.paused) audio.pause();
      else if (words.length && !audio.ended) audio.play();
      else readPage();
    },
    next() { readPage({ turnFirst: true }); },
    stop() { unload(); },
  };
  playButton.addEventListener("click", actions.play);
  nextButton.addEventListener("click", actions.next);

  function save(changes) {
    settings = { ...settings, ...changes };
    chrome.storage?.local.set(changes); // undefined after an extension reload
  }

  function voiceChanged() {
    save({ voice: voiceSelect.value, rate: rateSelect.value });
    if (!words.length || audio.ended) return;
    // Playing: continue from the same word. Paused: the next Play reads the page anew.
    if (audio.paused) unload();
    else readPage({ resumeAt: current });
  }
  voiceSelect.addEventListener("change", voiceChanged);
  rateSelect.addEventListener("change", voiceChanged);
  autoBox.addEventListener("change", () => save({ autoTurn: autoBox.checked }));

  $("settings").addEventListener("click", () => {
    const panel = $("panel");
    panel.hidden = !panel.hidden;
    $("settings").setAttribute("aria-expanded", String(!panel.hidden));
  });

  function setMargins(cropTop, cropBottom) {
    if (cropTop !== settings.cropTop || cropBottom !== settings.cropBottom) {
      save({ cropTop, cropBottom });
      unload(); // the next Play reads the page with the new margins
    }
    showSettings(); // also replaces text that was not a valid number
  }
  for (const input of Object.values(cropInputs)) {
    input.addEventListener("change", () => setMargins(
      ...["cropTop", "cropBottom"].map((key) =>
        logic.clampCrop(cropInputs[key].valueAsNumber / 100, settings[key])),
    ));
  }
  $("resetMargins").addEventListener("click", () =>
    setMargins(logic.DEFAULTS.cropTop, logic.DEFAULTS.cropBottom));

  archiveInput.addEventListener("change", () => {
    save({ archivePages: logic.clampPages(archiveInput.valueAsNumber, settings.archivePages) });
    showSettings();
  });
  archiveButton.addEventListener("click", archivePages);

  function highlightChanged() {
    save({ highlight: highlightSelect.value, tint: tintSelect.value });
    showSettings();
    if (!words.length) return;
    groups = logic.groupWords(words, settings.highlight);
    redrawPaused();
  }
  highlightSelect.addEventListener("change", highlightChanged);
  tintSelect.addEventListener("change", highlightChanged);

  diagnosticsBox.addEventListener("change", () => {
    save({ diagnostics: diagnosticsBox.checked });
    showDiagnostics();
  });

  function showDiagnostics(changes) {
    lastRead = { ...lastRead, ...changes };
    $("diagnosticsText").hidden = !settings.diagnostics;
    $("diagnosticsText").textContent = logic.describeRead(lastRead);
  }

  function showSettings() {
    voiceSelect.value = settings.voice;
    rateSelect.value = settings.rate;
    autoBox.checked = settings.autoTurn;
    for (const [key, input] of Object.entries(cropInputs)) {
      input.value = Math.round(settings[key] * 100);
    }
    highlightSelect.value = settings.highlight;
    tintSelect.value = settings.tint;
    for (const tint of Object.keys(logic.TINTS)) {
      marks.classList.toggle(tint, tint === settings.tint);
    }
    archiveInput.value = settings.archivePages;
    diagnosticsBox.checked = settings.diagnostics;
    showDiagnostics();
  }

  // Manual page turns and resizes make the boxes wrong. isTrusted excludes our
  // own synthetic page turn.
  const { signal } = lifetime;
  window.addEventListener("resize", unload, { signal });
  window.addEventListener("scroll", redrawPaused, { capture: true, passive: true, signal });
  window.addEventListener("keydown", (event) => {
    if (!event.isTrusted || host.style.display === "none") return;
    // Outside the closed shadow root, events from the player only show its host.
    const source = event.target === host ? root.activeElement : event.composedPath()[0];
    if (logic.isTextField(source)) return;
    const action = logic.shortcutFor(event);
    if (action) {
      event.preventDefault();
      event.stopImmediatePropagation();
      if (!event.repeat) actions[action]();
    } else if (PAGE_KEYS.includes(event.key) && event.target !== host) {
      unload();
    }
  }, { capture: true, signal });
  window.addEventListener("click", (event) => {
    const chevron = event.isTrusted && event.target.closest?.(CHEVRON_SELECTOR);
    if (chevron && !isInMargins(chevron)) unload();
  }, { capture: true, signal });

  // Chrome drops this listener itself when the extension is reloaded.
  chrome.runtime.onMessage.addListener((message) => {
    if (message.type === "captured" && message.id === generation) host.style.visibility = "";
  });

  // Sent by the copy of this script that replaces this one.
  host.addEventListener(DISPOSE_EVENT, () => {
    unload();
    audio.close();
    lifetime.abort();
  }, { once: true });

  showSettings();
  chrome.storage.local.get(Object.keys(logic.DEFAULTS)).then((stored) => {
    settings = logic.parseSettings(stored, VOICES, RATES);
    showSettings();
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
