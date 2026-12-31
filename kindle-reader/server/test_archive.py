"""Run with: python -m unittest -v"""

import asyncio
import json
import tempfile
from pathlib import Path
from unittest import mock

import main
from test_read_page import ServerTest, screenshot


async def http(method, path, body=b"", content_type="application/json"):
    """Send a request through the app's routes. Returns (status, headers, body)."""
    sent = []
    received = [{"type": "http.request", "body": body, "more_body": False}]
    headers = [(b"host", b"127.0.0.1")]
    if content_type:
        headers.append((b"content-type", content_type.encode()))
    scope = {
        "type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1",
        "method": method, "scheme": "http", "path": path, "raw_path": path.encode(),
        "root_path": "", "query_string": b"", "headers": headers,
        "client": ("127.0.0.1", 1), "server": ("127.0.0.1", 8000),
    }

    async def receive():
        if not received:
            await asyncio.Event().wait()  # the client stays connected
        return received.pop()

    async def send(message):
        sent.append(message)

    await main.app(scope, receive, send)
    content = b"".join(message.get("body", b"") for message in sent)
    return sent[0]["status"], dict(sent[0]["headers"]), content


class ArchiveTest(ServerTest):
    def setUp(self):
        super().setUp()
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        patcher = mock.patch.object(main, "archive", main.Archive(self.folder))
        patcher.start()
        self.addCleanup(patcher.stop)

    async def save(self, text="oui", image=None, **fields):
        """Archive a page with this text. Returns (status, response)."""
        self.ocr.recognize.return_value = [main.WordBox(text, 10, 5, 30, 10)]
        main.ocr_cache = main.LRUCache(2)  # the screenshots all look the same
        body = {
            "image_base64": image or screenshot(), "crop_top": 0.1, "crop_bottom": 0.1,
        } | fields
        status, _, content = await http("POST", "/archive/save", json.dumps(body).encode())
        return status, json.loads(content)

    async def get(self, path):
        status, _, content = await http("GET", path)
        return status, json.loads(content)

    def files(self):
        return sorted(
            str(path.relative_to(self.folder))
            for path in self.folder.rglob("*") if path.is_file()
        )

    async def test_save(self):
        status, reply = await self.save(book="Livre", voice="fr-FR-HenriNeural")
        self.assertEqual(status, 200)
        self.assertEqual(reply, {"saved": True, "index": 1, "count": 1, "max_pages": 50})
        self.assertEqual(
            self.files(),
            ["index.json", "pages/0001.json", "pages/0001.mp3", "pages/0001.png"],
        )
        index = (await self.get("/archive"))[1]
        self.assertEqual((index["book"], index["count"]), ("Livre", 1))
        self.assertIsNotNone(index["updated_at"])
        self.assertEqual([page["index"] for page in index["pages"]], [1])

        page = (await self.get("/archive/page/1"))[1]
        # The saved image is cropped, and the boxes are in its pixels.
        self.assertEqual((page["image_width"], page["image_height"]), (100, 160))
        self.assertEqual(page["words"], [
            {"text": "oui", "x": 10, "y": 5, "w": 30, "h": 10, "start": 0, "end": 1},
        ])
        self.assertEqual((page["voice"], page["rate"]), ("fr-FR-HenriNeural", "+0%"))
        self.assertEqual(page["text_hash"], index["pages"][0]["text_hash"])
        self.assertFalse(page["dark"])

        await self.save("non", screenshot("black", "white"), book="Autre")
        self.assertTrue((await self.get("/archive/page/2"))[1]["dark"])
        self.assertEqual((await self.get("/archive"))[1]["book"], "Livre")

    async def test_consecutive_duplicates_are_saved_once(self):
        saved = [(await self.save(text))[1]["saved"] for text in ("un", "un", "deux", "un")]
        self.assertEqual(saved, [True, False, True, True])
        self.assertEqual((await self.get("/archive"))[1]["count"], 3)

    async def test_live_reading_is_reused(self):
        await self.read()
        body = {"image_base64": screenshot(), "crop_top": 0.1, "crop_bottom": 0.1}
        status, _, _ = await http("POST", "/archive/save", json.dumps(body).encode())
        self.assertEqual((status, self.calls()), (200, (1, 1)))

    async def test_cap(self):
        for i in range(50):
            self.assertEqual((await self.save(f"mot{i}"))[1]["count"], i + 1)
        calls = self.calls()
        status, reply = await self.save("encore")
        self.assertEqual((status, reply["detail"]), (409, "The archive is full (50 pages)."))
        self.assertEqual(self.calls(), calls)  # refused before any work
        self.assertEqual((await self.get("/archive"))[1]["count"], 50)
        self.assertEqual((await self.save("encore", reset=True))[1]["count"], 1)
        self.assertEqual(len(self.files()), 4)

    async def test_failed_page_does_not_reset(self):
        await self.save("un")
        self.assertEqual((await self.save("—", reset=True))[0], 422)
        self.assertEqual((await self.get("/archive"))[1]["count"], 1)

    async def test_files(self):
        await self.save()
        status, headers, content = await http("GET", "/archive/file/1.mp3")
        self.assertEqual((status, content), (200, b"mp3"))
        self.assertEqual(headers[b"content-type"], b"audio/mpeg")
        self.assertEqual(headers[b"cross-origin-resource-policy"], b"same-origin")
        status, headers, content = await http("GET", "/archive/file/1.png")
        self.assertEqual((status, headers[b"content-type"]), (200, b"image/png"))
        self.assertTrue(content.startswith(b"\x89PNG"))

        (self.folder / "secret.png").write_bytes(b"secret")
        for path, expected in {
            "/archive/file/1.json": 422, "/archive/file/1.PNG": 422,
            "/archive/file/x.png": 422, "/archive/file/1.x.png": 422,
            "/archive/file/0.png": 404, "/archive/file/-1.png": 404,
            "/archive/file/2.png": 404, "/archive/file/../secret.png": 404,
            "/archive/page/2": 404, "/archive/page/x": 422,
        }.items():
            with self.subTest(path):
                status, _, content = await http("GET", path)
                self.assertEqual(status, expected)
                self.assertNotIn(b"secret", content)

    async def test_websites_cannot_save(self):
        body = json.dumps({"image_base64": screenshot(), "reset": True}).encode()
        for content_type in (None, "text/plain"):
            status, _, _ = await http("POST", "/archive/save", body, content_type)
            self.assertEqual(status, 415)

    async def test_delete_keeps_other_files(self):
        await self.save()
        for name in ("notes.txt", "pages/photo.png"):
            (self.folder / name).write_text("mine")
        status, _, content = await http("DELETE", "/archive")
        self.assertEqual((status, json.loads(content)["count"]), (200, 0))
        self.assertEqual(self.files(), ["notes.txt", "pages/photo.png"])
        self.assertEqual((await self.get("/archive/page/1"))[0], 404)
        self.assertEqual((await http("DELETE", "/archive"))[0], 200)  # already empty

    async def test_offline_player(self):
        status, _, content = await http("GET", "/offline")
        self.assertEqual(status, 200)
        self.assertIn(b"globalThis.pageReaderLogic = {", content)
        self.assertNotRegex(content, rb"(?:src|href)=.https?://")
