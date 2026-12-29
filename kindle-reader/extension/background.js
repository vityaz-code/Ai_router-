const READER_ORIGIN = "https://lesen.amazon.de";
const ENDPOINT = "http://127.0.0.1:8000/read-page";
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
    files: ["content.js"],
  });
});

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (message.type !== "read-page" || !sender.tab) return;
  readPage(sender.tab.id, message)
    .then((data) => sendResponse({ ok: true, data }))
    .catch((error) => sendResponse({ ok: false, error: error.message }));
  return true; // keep the channel open for the async response
});

async function readPage(tabId, { voice, rate, crop_top, crop_bottom }) {
  const image = await capture(tabId);
  await chrome.tabs.sendMessage(tabId, { type: "captured" });

  let response;
  try {
    response = await fetch(ENDPOINT, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        image_base64: image.split(",", 2)[1], voice, rate, crop_top, crop_bottom,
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
    throw new Error(typeof detail === "string" ? detail : `Server error ${response.status}`);
  }
  if (!body) throw new Error("The server sent an invalid response.");
  return { ...body, imageWidth: await imageWidth(image) };
}

async function imageWidth(dataUrl) {
  const bitmap = await createImageBitmap(await (await fetch(dataUrl)).blob());
  const { width } = bitmap;
  bitmap.close();
  return width;
}

async function capture(tabId) {
  for (let attempt = 1; ; attempt++) {
    // captureVisibleTab takes whichever tab is active, so make sure it is ours.
    const tab = await chrome.tabs.get(tabId);
    if (!tab.active) throw new Error("Keep the book tab in front while a page loads.");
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
