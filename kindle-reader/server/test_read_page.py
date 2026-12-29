"""Run with: python -m unittest -v"""

import base64
import io
import unittest
from unittest import mock

from fastapi import HTTPException
from PIL import Image

import main


def screenshot(page="white", header="white"):
    image = Image.new("RGB", (100, 200), page)
    image.paste(header, (0, 0, 100, 20))
    buffer = io.BytesIO()
    image.save(buffer, "PNG")
    return base64.b64encode(buffer.getvalue()).decode()


class ReadPageTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.ocr = mock.AsyncMock()
        self.ocr.recognize.return_value = [main.WordBox("oui", 10, 5, 30, 10)]
        self.tts = mock.AsyncMock(return_value=(b"mp3", [main.Boundary("oui", 0, 1)]))
        for name, value in {
            "ocr": self.ocr, "synthesize": self.tts,
            "ocr_cache": main.LRUCache(2), "speech_cache": main.LRUCache(2),
        }.items():
            patcher = mock.patch.object(main, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    async def read(self, image=None, **fields):
        fields = {"crop_top": 0.1, "crop_bottom": 0.1} | fields
        request = main.ReadPageRequest(image_base64=image or screenshot(), **fields)
        return await main.read_page(request)

    def calls(self):
        return self.ocr.recognize.await_count, self.tts.await_count

    async def test_boxes_are_in_full_screenshot_pixels(self):
        self.assertEqual((await self.read(crop_top=0.1)).words[0].y, 25)
        self.assertEqual((await self.read(crop_top=0.25)).words[0].y, 55)
        self.assertEqual((await self.read(crop_top=0)).words[0].y, 5)

    async def test_same_page_is_cached(self):
        first = await self.read()
        self.assertEqual(await self.read(), first)
        await self.read(screenshot(header="black"))  # only the cropped part differs
        self.assertEqual(self.calls(), (1, 1))

    async def test_new_voice_or_rate_reuses_ocr(self):
        await self.read()
        await self.read(rate="+25%")
        await self.read(voice="fr-FR-HenriNeural")
        self.assertEqual(self.calls(), (1, 3))
        await self.read(voice="de-DE-KatjaNeural")  # another OCR language
        self.assertEqual(self.calls(), (2, 4))

    async def test_failed_speech_is_not_cached(self):
        self.tts.side_effect = [OSError("offline"), self.tts.return_value]
        with self.assertRaises(HTTPException):
            await self.read()
        await self.read()
        self.assertEqual(self.calls(), (1, 2))


class LRUCacheTest(unittest.TestCase):
    def test_drops_the_least_recently_used(self):
        cache = main.LRUCache(2)
        cache.put("a", 1)
        cache.put("b", 2)
        cache.get("a")
        cache.put("c", 3)
        self.assertEqual([cache.get(k) for k in "abc"], [1, None, 3])
        self.assertEqual(cache.stats(),
                         {"entries": 2, "max_entries": 2, "hits": 3, "misses": 1})


if __name__ == "__main__":
    unittest.main()
