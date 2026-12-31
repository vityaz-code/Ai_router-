const READER_ORIGIN = "https://lesen.amazon.de";
const SERVER = "http://127.0.0.1:8000";
// Chrome stops a service worker whose fetch takes 30 s to respond. Give up just
// before that, so the player shows an error instead of hanging.
const TIMEOUT_MS = 28_000;

// The toolbar click also grants activeTab, which captureVisibleTab requires.
// A click on the in-page player would not grant it.
chrome.action.onClicked.addListener(async (tab) => {
  const isReader = tab.url && new URL(tab.url).origin === READER_ORIGIN;
  await chrome.action.setBadgeText({ tabId: tab.id, text: isReader ? "" : "✕" });
  if (!isReader) return;
  await chrome.scripting.executeScript({
    target: { tabId: tab.id },
    files: ["logic.js", "content.js"],
  });
});

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message.type !== "read-page" || !sender.tab) return;
  readPage(sender.tab.id, message)
    .then((data) => sendResponse({ ok: true, data }))
    .catch(({ message: error, reason }) => sendResponse({ ok: false, error, reason }));
  return true; // keep the channel open for the async response
});

/** With `archive` ({reset, book}), the page is saved for the offline player instead. */
async function readPage(tabId, { id, voice, rate, crop_top, crop_bottom, archive }) {
  const image = await capture(tabId);
  await chrome.tabs.sendMessage(tabId, { type: "captured", id });

  let response;
  try {
    response = await fetch(SERVER + (archive ? "/archive/save" : "/read-page"), {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        image_base64: image.split(",", 2)[1], voice, rate, crop_top, crop_bottom,
        ...archive,
      }),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
  } catch (error) {
    throw new Error(
      error.name === "TimeoutError"
        ? "The local server took too long."
        : "Cannot reach the server at 127.0.0.1:8000. Is it running?",
    );
  }
  const body = await response.json().catch(() => null);
  if (!response.ok) {
    const detail = body?.detail;
    throw failure(
      typeof detail === "string" ? detail : `Server error ${response.status}`,
      response.status === 422 ? "no-text" : undefined,
    );
  }
  if (!body) throw new Error("The server sent an invalid response.");
  return archive ? body : { ...body, ...(await inspect(image)) };
}

/** An error with a `reason` that content.js can act on. */
function failure(message, reason) {
  return Object.assign(new Error(message), { reason });
}

/** The screenshot's width, and whether the page is dark, for the highlight colors. */
async function inspect(dataUrl) {
  const bitmap = await createImageBitmap(await (await fetch(dataUrl)).blob());
  const { width, height } = bitmap;
  const size = 32;
  const context = new OffscreenCanvas(size, size).getContext("2d");
  // The middle of the page, without Kindle's toolbar, footer and side margins.
  context.drawImage(
    bitmap, width * 0.2, height * 0.2, width * 0.6, height * 0.6, 0, 0, size, size,
  );
  bitmap.close();
  const { data } = context.getImageData(0, 0, size, size);
  let light = 0;
  for (let i = 0; i < data.length; i += 4) {
    light += 0.2126 * data[i] + 0.7152 * data[i + 1] + 0.0722 * data[i + 2];
  }
  return { imageWidth: width, dark: light / (size * size) < 100 };
}

async function capture(tabId) {
  for (let attempt = 1; ; attempt++) {
    // captureVisibleTab takes whichever tab is active, so make sure it is ours.
    const tab = await chrome.tabs.get(tabId);
    if (!tab.active) {
      throw failure("Keep the book tab in front while a page loads.", "tab-hidden");
    }
    try {
      return await chrome.tabs.captureVisibleTab(tab.windowId, { format: "png" });
    } catch (error) {
      // Chrome allows two screenshots per second. Cached pages load faster than that.
      if (/MAX_CAPTURE_VISIBLE_TAB/.test(error.message) && attempt < 4) {
        await new Promise((resolve) => setTimeout(resolve, 400));
        continue;
      }
      if (/permission|activeTab/i.test(error.message)) {
        throw new Error("Click the extension's toolbar icon twice, then press Play.");
      }
      throw error;
    }
  }
}
