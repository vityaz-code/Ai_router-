# Kindle Page Reader

A Chrome extension and a local server that read the visible page of
`lesen.amazon.de` aloud and highlight each spoken word. The highlight is a
separate overlay; Kindle's own highlights and notes are never touched.

```
toolbar click -> player on the page -> Play
  background.js: screenshot of the tab -> POST http://127.0.0.1:8000/read-page
  server: crop -> OCR (Tesseract) -> speech (edge-tts) -> word timings
  content.js: plays the MP3 and moves the highlight
```

OCR runs on your computer. The recognized page text is sent to Microsoft's online
speech service by `edge-tts`, so an internet connection is required. Pages saved in the
[archive](#offline-archive) can be played without one.

## Setup

Requires Python 3.10+, Chrome 116+ and Tesseract with a language pack for each
language you read (`fra`, `deu`, `eng`).

| System | Tesseract |
| --- | --- |
| Debian, Ubuntu | `sudo apt install tesseract-ocr tesseract-ocr-fra tesseract-ocr-deu` |
| macOS | `brew install tesseract tesseract-lang` |
| Windows | Install a [UB Mannheim build](https://github.com/UB-Mannheim/tesseract/wiki), select the languages in the installer, and add its folder to `PATH` |

Start the server:

```bash
cd kindle-reader/server
python3 -m venv .venv
source .venv/bin/activate        # Windows: .venv\Scripts\activate
pip install -r requirements.txt
python main.py
```

Check it with `curl http://127.0.0.1:8000/health`. `ocr.available` must be `true`
and `ocr.languages` must include your language.

Load the extension: open `chrome://extensions`, turn on **Developer mode**, click
**Load unpacked** and select `kindle-reader/extension`.

## Use

1. Open a book on `https://lesen.amazon.de`.
2. Click the extension's toolbar icon. This shows the player and lets the
   extension take screenshots of this tab. Another click hides the player.
3. Press ▶.

| Control | Shortcut | Action |
| --- | --- | --- |
| ▶ / ⏸ | `Alt+P` | Play or pause. While a page is loading it shows ⏹ and cancels |
| ⏭ | `Alt+N` | Turn the page and read the next one |
| | `Alt+S` | Stop and clear the highlight |
| Voice, rate | | Apply at once while playing, from the current word |
| Auto | | At the end of a page, turn it and keep reading. Off by default |
| ⚙ Top, Bottom | | Height of Kindle's toolbar and footer to ignore, 0–40% of the window. ↺ resets both to 8% |
| ⚙ Highlight | | How much the marker trail covers: the current phrase (default), the whole sentence, or only the current word |
| ⚙ Highlight color | | Amber, sage or rose |
| ⚙ Archive | | Save this page and the following ones for offline listening, see below |
| ⚙ Diagnostics | | Show details about the last page. Off by default |

On a Mac, `Alt` is `Option`. Shortcuts use the key's position on a US keyboard, work
only while the player is visible, and are ignored while you type in a text field.
All settings are saved in Chrome and restored the next time.

Auto stops when you pause, stop, turn the page yourself or resize the window, and
when a page cannot be read. The player then shows the reason, if there is one.

The highlight is drawn like a marker pen: a stronger patch moves over the current word
and leaves a lighter trail from the start of the phrase or sentence. Phrases end at
punctuation, or after 8 words; sentences are divided after 30. On Kindle's dark theme
the colors lighten the page instead of darkening it.

The voice also selects the OCR language, so choose one that matches the book.
Changing the voice or rate during playback continues from the current word.

The server keeps the last 64 recognized pages and the last 64 recordings in memory;
each voice and rate of a page is a separate recording. Reading a page again with the
same settings is almost immediate. A new voice or rate has to be synthesized once.
Restarting the server clears the cache.

## Offline archive

Save up to 50 pages, then listen to them without Kindle or an internet connection. The
archive holds screenshots and recordings of your book, so keep it for your own use, and
check that Amazon's terms and your local law allow such a copy.

1. Open the first page you want, choose the voice and rate, and open **⚙**.
2. Set the number of pages (1–50) next to **Archive** and press **Start**. The player
   shows `Archiving 12/50…` while the extension saves a page, turns it and continues.
   Keep the book tab in front; if you switch tabs, it waits for you.
3. When it is done, open `http://127.0.0.1:8000/offline`. Only the local server has to
   be running.

⏹, `Alt+S`, turning the page yourself or resizing the window cancels. Pages saved so far
stay. To continue, press **Start** on the last archived page or the one after it: new
pages are added to the archive, and a page with the same text as the last one is not
saved twice. The archive never holds more than 50 pages. To begin a new one, tick
**Replace old**, which deletes the old pages once the first new one is ready.

Archiving stops at a page without text and when the page no longer turns, for example at
the end of the book. To get past a picture, turn the page yourself and press **Start**.

In the offline player, `Space` plays and pauses, `←` and `→` change the page. The rate
there applies on top of the rate the page was archived with.

The files are in `server/archive`, or in the folder named by the environment variable
`ARCHIVE_DIR`. To delete them: `curl -X DELETE http://127.0.0.1:8000/archive`.

## API

`GET /health` returns the server and OCR status, and cache hits and misses.

`POST /read-page`

| Field | Default | Meaning |
| --- | --- | --- |
| `image_base64` | required | Screenshot, with or without a `data:` prefix |
| `crop_top`, `crop_bottom` | `0.08` | Fraction of the height to ignore; the extension sends its own values |
| `voice` | `fr-FR-DeniseNeural` | edge-tts voice |
| `rate` | `+0%` | edge-tts rate |

Returns `{audio_base64, mime, words, stats}`. Each word is
`{text, x, y, w, h, start, end}`: pixels of the full screenshot, and seconds.

| `stats` field | Meaning |
| --- | --- |
| `ocr_ms`, `tts_ms` | Time for text recognition and speech, or `null` if cached |
| `total_ms` | Time for the whole request on the server |
| `cache_hit` | `true` if neither recognition nor speech had to run |
| `word_count` | Recognized words, not counting lone punctuation marks |
| `aligned_count` | Words timed by the speech service. The rest are estimated |

Errors have a `detail` message: `400` bad image, `422` invalid field or no text on
the page, `502` speech failed, `503` OCR unavailable.

| Archive endpoint | Meaning |
| --- | --- |
| `POST /archive/save` | Same fields as `/read-page`, plus `book` (label for a new archive) and `reset` (delete the old pages first). Returns `{saved, index, count, max_pages}`; `saved` is `false` for a repeated page. `409` if the archive is full |
| `GET /archive` | `index.json`: `book`, `count`, `max_pages`, `updated_at`, `pages` |
| `GET /archive/page/{index}` | Words, voice, rate, `dark`, image size, `image_url` and `audio_url`. Boxes are in pixels of the saved image, which has no toolbar or footer |
| `GET /archive/file/{index}.png`, `.mp3` | The page image or recording |
| `DELETE /archive` | Delete all archived pages. Other files in the folder stay |
| `GET /offline` | The offline player |

To use another OCR engine, implement `OCRProvider` in `server/main.py` and assign
it to `ocr`.

## Troubleshooting

Turn on **⚙ Diagnostics** and read a page. The player then shows, for example:

```
1.42 s · cache miss (OCR 210 ms, speech 980 ms) · aligned 198/200 (99%) · page turn: button
```

| Part | Meaning |
| --- | --- |
| `1.42 s` | From the screenshot to the start of playback |
| `cache` | Whether the server already had the page with this voice and rate |
| `aligned` | Words timed by the speech service. If this is low, the highlight drifts: check that the voice matches the book's language |
| `page turn` | How the last page turn was made: `button`, or `arrow key` if Kindle's button was not found |

**Kindle's toolbar or page number is read aloud, or the first or last line is
missing.** Adjust Top and Bottom under ⚙.

**"The page did not turn."** Amazon can change the reader's page at any time, and the
button selectors in this extension have not been checked against the live site.

1. If Diagnostics shows `arrow key (no button found)`, the selector is out of date.
   Click the page once, then press → yourself. If the page turns, Kindle probably
   ignores simulated key presses, so the selector has to be fixed.
2. Open DevTools (F12) on the book page and move the pointer over the right edge, so
   that Kindle shows its arrow. Right-click the arrow and choose **Inspect**, or list
   candidates in the console:

   ```js
   [...document.querySelectorAll("button, [role=button], [id*=chevron], [class*=chevron]")]
     .filter((e) => e.getBoundingClientRect().left > innerWidth / 2)
     .map((e) => `${e.localName}#${e.id}.${e.getAttribute("class")} ${e.ariaLabel}`)
   ```

3. Test a candidate: `document.querySelector("<selector>").click()` must turn the page.
4. Put it in `NEXT_PAGE_SELECTOR` in `extension/content.js`. If the previous-page and
   next-page arrows have new names, update `CHEVRON_SELECTOR` too; it detects your own
   clicks on them.
5. Reload the extension in `chrome://extensions` and click its toolbar icon on the book
   page. The page itself does not need a reload.

A button inside the Top or Bottom margin is never pressed and also counts as not found.
If Diagnostics shows `button` but the page stays, the selector matches the wrong
element.

## Tests

```bash
cd kindle-reader/server
python -m unittest -v

cd ..
node --test tests/*.test.js      # Node 20+; nothing to install
```

The Python tests need the packages from `requirements.txt`, but not Tesseract or a
network.

## Limits

- The extension has not been tested on the live Kindle site, see Troubleshooting.
- Auto stops at a page without text, such as a full-page picture or a blank page.
  Press ⏭ to skip it.
- At the end of the book, or if Kindle ignores the page turn, Auto tries for a few
  seconds and then reports that the page did not turn. The same happens if two
  consecutive pages have exactly the same text.
- There is a short pause between pages, because the next page is not prepared ahead.
- The book tab must be in front while a page is being read in. If you switch tabs,
  the current page plays to its end and Auto continues when you come back.
- Shortcuts do not work while the focus is inside an embedded frame.
- Arrow keys, Page Up/Down, Kindle's page arrows and window resizing stop playback.
  Other ways of turning the page (swiping, the table of contents) are not
  noticed: use ⏭, or change the voice or rate, to reload.
- Phrases and sentences follow the recognized punctuation, so a misread period or an
  unusual abbreviation can end one early.
- Pages with images, tables or unusual layouts may be read in the wrong order.
