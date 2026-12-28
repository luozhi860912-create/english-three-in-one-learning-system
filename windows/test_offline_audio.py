import io
import tempfile
import threading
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
    def test_recover_creates_missing_audio_root_parents(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "not-yet-created" / "offline-audio"
            manager = OfflineAudioManager(root, lambda *_: wave_bytes(0))
            manager.recover()
            self.assertTrue((root / "local_db" / "audio_jobs").is_dir())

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

    def test_repeated_live_prepare_does_not_restart_or_clear_job(self):
        with tempfile.TemporaryDirectory() as directory:
            entered = threading.Event()
            release = threading.Event()
            calls = []

            def synth(*_):
                calls.append(1)
                entered.set()
                release.wait(2)
                return wave_bytes(3)

            manager = OfflineAudioManager(Path(directory), synth)
            meta = {"task_id": "same-task"}
            items = [{"item_id": "one", "language": "en", "text": "one"}]
            first = manager.prepare(meta, items)
            self.assertTrue(entered.wait(2))
            before = manager._job_path(first["job_id"]).read_text(encoding="utf-8")
            again = manager.prepare(meta, items)
            after = manager._job_path(first["job_id"]).read_text(encoding="utf-8")
            self.assertEqual(again["job_id"], first["job_id"])
            self.assertEqual(before, after)
            self.assertEqual(len(calls), 1)
            release.set()
            deadline = time.time() + 5
            while time.time() < deadline and manager.get_job(first["job_id"])["status"] not in {"ready", "failed"}:
                time.sleep(0.01)
            self.assertEqual(manager.get_job(first["job_id"])["status"], "ready")

    def test_cancel_during_synthesis_is_not_published_ready(self):
        with tempfile.TemporaryDirectory() as directory:
            entered = threading.Event()
            release = threading.Event()

            def synth(*_):
                entered.set()
                release.wait(2)
                return wave_bytes(4)

            manager = OfflineAudioManager(Path(directory), synth)
            job = manager.prepare({"task_id": "cancel-task"}, [{"item_id": "one", "language": "en", "text": "one"}])
            self.assertTrue(entered.wait(2))
            self.assertEqual(manager.cancel(job["job_id"])["status"], "cancelling")
            release.set()
            deadline = time.time() + 5
            while time.time() < deadline and manager.get_job(job["job_id"])["status"] != "cancelled":
                time.sleep(0.01)
            self.assertEqual(manager.get_job(job["job_id"])["status"], "cancelled")
            self.assertFalse(manager._queue_path(job["queue_id"]).exists())

    def test_corrupt_content_addressed_object_is_repaired(self):
        with tempfile.TemporaryDirectory() as directory:
            manager = OfflineAudioManager(Path(directory), lambda *_: wave_bytes(5))
            raw = wave_bytes(6)
            saved = manager._save_audio(raw)
            object_path = manager._object_path(saved["audio_sha256"])
            object_path.write_bytes(wave_bytes(7))
            self.assertFalse(manager._valid_object(saved["audio_sha256"], saved["bytes"]))
            repaired = manager._save_audio(raw)
            self.assertEqual(repaired["audio_sha256"], saved["audio_sha256"])
            self.assertTrue(manager._valid_object(saved["audio_sha256"], saved["bytes"]))


if __name__ == "__main__":
    unittest.main()
