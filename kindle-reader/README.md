# Kindle Page Reader (step 1 MVP)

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
speech service by `edge-tts`, so an internet connection is required.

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
| ⚙ | | Height of Kindle's toolbar and footer to ignore, 0–40% of the window |

On a Mac, `Alt` is `Option`. Shortcuts use the key's position on a US keyboard, work
only while the player is visible, and are ignored while you type in a text field.
All settings are saved in Chrome and restored the next time.

Auto stops when you pause, stop, turn the page yourself or resize the window, and
when a page cannot be read. The player then shows the reason, if there is one.

The voice also selects the OCR language, so choose one that matches the book.
Changing the voice or rate during playback continues from the current word.

The server keeps the last 64 recognized pages and the last 64 recordings in memory;
each voice and rate of a page is a separate recording. Reading a page again with the
same settings is almost immediate. A new voice or rate has to be synthesized once.
Restarting the server clears the cache.

## API

`GET /health` returns the server and OCR status, and cache hits and misses.

`POST /read-page`

| Field | Default | Meaning |
| --- | --- | --- |
| `image_base64` | required | Screenshot, with or without a `data:` prefix |
| `crop_top`, `crop_bottom` | `0.08` | Fraction of the height to ignore; the extension sends its own values |
| `voice` | `fr-FR-DeniseNeural` | edge-tts voice |
| `rate` | `+0%` | edge-tts rate |

Returns `{audio_base64, mime, words}`. Each word is `{text, x, y, w, h, start, end}`:
pixels of the full screenshot, and seconds.

Errors have a `detail` message: `400` bad image, `422` invalid field or no text on
the page, `502` speech failed, `503` OCR unavailable.

To use another OCR engine, implement `OCRProvider` in `server/main.py` and assign
it to `ocr`.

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
- Pages with images, tables or unusual layouts may be read in the wrong order.
