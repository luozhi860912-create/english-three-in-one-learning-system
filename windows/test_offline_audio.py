import io
import tempfile
import time
import unittest
import wave
from pathlib import Path

from offline_audio import OfflineAudioManager


def wave_bytes(marker: int) -> bytes:
    output = io.BytesIO()
    with wave.open(output, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(8000)
        wav.writeframes(bytes((marker, 0)) * 800)
    return output.getvalue()


class OfflineAudioTests(unittest.TestCase):
    def test_preparation_is_content_addressed_and_idempotent(self):
        with tempfile.TemporaryDirectory() as directory:
            calls = []

            def synth(text, language, rate):
                calls.append((text, language, rate))
                return wave_bytes(1 if language == "en" else 2)

            manager = OfflineAudioManager(Path(directory), synth)
            meta = {"task_kind": "article", "task_id": "pack-a", "revision": "1", "title": "fixture"}
            items = [
                {"item_id": "u1-en", "unit_id": "u1", "type": "sentence_en", "language": "en", "text": "Hello."},
                {"item_id": "u2-en", "unit_id": "u2", "type": "sentence_en", "language": "en", "text": "Hello."},
                {"item_id": "u1-zh", "unit_id": "u1", "type": "sentence_zh", "language": "zh", "text": "你好。"},
            ]
            response = manager.prepare(meta, items)
            self.assertIn(response["status"], {"queued", "running", "ready"})
            deadline = time.time() + 5
            while time.time() < deadline:
                result = manager.get_job(response["job_id"])
                if result["status"] in {"ready", "failed"}:
                    break
                time.sleep(0.01)
            self.assertEqual(result["status"], "ready")
            self.assertEqual(result["done"], 3)
            self.assertEqual(len(calls), 2, "identical request should synthesize once")
            queue = manager.load_queue(response["queue_id"])
            self.assertEqual(queue["item_count"], 3)
            self.assertTrue(all(item["relative_path"].startswith("audio/") for item in queue["items"]))
            again = manager.prepare(meta, items)
            self.assertEqual(again["status"], "ready")
            self.assertEqual(len(calls), 2)

    def test_rejects_duplicate_item_ids_and_invalid_audio(self):
        with tempfile.TemporaryDirectory() as directory:
            manager = OfflineAudioManager(Path(directory), lambda *_: b"bad")
            with self.assertRaises(ValueError):
                manager.prepare({"task_id": "p"}, [
                    {"item_id": "same", "language": "en", "text": "one"},
                    {"item_id": "same", "language": "en", "text": "two"},
                ])
            result = manager.prepare({"task_id": "p"}, [{"item_id": "bad", "language": "en", "text": "one"}])
            deadline = time.time() + 5
            while time.time() < deadline:
                result = manager.get_job(result["job_id"])
                if result["status"] in {"ready", "failed"}:
                    break
                time.sleep(0.01)
            self.assertEqual(result["status"], "failed")
            self.assertFalse(result["queue_ready"])


if __name__ == "__main__":
    unittest.main()
