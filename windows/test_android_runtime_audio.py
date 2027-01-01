import hashlib
import http.client
import importlib.util
import io
import json
import shutil
import sys
import tempfile
import threading
import unittest
import wave
from pathlib import Path


def wave_bytes(marker: int) -> bytes:
    output = io.BytesIO()
    with wave.open(output, "wb") as stream:
        stream.setnchannels(1)
        stream.setsampwidth(2)
        stream.setframerate(8000)
        stream.writeframes(bytes((marker, 0)) * 800)
    return output.getvalue()


class AndroidRuntimeAudioIntegrityTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        runtime = self.root / "runtime"
        runtime.mkdir()
        source = Path(__file__).parents[1] / "android" / "app" / "src" / "main" / "assets" / "runtime"
        shutil.copy2(source / "server.py", runtime / "server.py")
        shutil.copy2(source / "learning_asset_protocol.py", runtime / "learning_asset_protocol.py")
        shutil.copy2(source / "offline_audio.py", runtime / "offline_audio.py")
        (runtime / "config.json").write_text(json.dumps({"port": 8790, "word_database": "", "fish_manifest": "", "fish_source_root": "", "learning_root": str(self.root / "packs")}), encoding="utf-8")
        spec = importlib.util.spec_from_file_location("test_android_runtime_server", runtime / "server.py")
        self.server_module = importlib.util.module_from_spec(spec)
        sys.path.insert(0, str(runtime))
        try:
            spec.loader.exec_module(self.server_module)
        finally:
            sys.path.remove(str(runtime))
        self.server_module.LEARNING_AUDIO_ROOT = self.root / "learning-audio"
        self.httpd = self.server_module.ThreadingHTTPServer(("127.0.0.1", 0), self.server_module.Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=2)
        self.temp.cleanup()

    def request(self, method, path, body=None):
        connection = http.client.HTTPConnection("127.0.0.1", self.httpd.server_port, timeout=5)
        connection.request(method, path, body=body, headers={"Content-Length": str(len(body or b""))})
        response = connection.getresponse()
        payload = response.read()
        result = (response.status, payload)
        connection.close()
        return result

    def test_has_checks_full_hash_and_reupload_preserves_valid_object(self):
        good = wave_bytes(1)
        sha = hashlib.sha256(good).hexdigest()
        status, _ = self.request("PUT", f"/api/offline-audio/object/{sha}", good)
        self.assertEqual(status, 200)
        status, body = self.request("GET", f"/api/offline-audio/has?sha256={sha}&bytes={len(good)}")
        self.assertEqual(status, 200)
        self.assertTrue(json.loads(body)["present"])

        object_path = self.server_module.learning_audio_object(sha)
        object_path.write_bytes(wave_bytes(2))
        status, body = self.request("GET", f"/api/offline-audio/has?sha256={sha}&bytes={len(good)}")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["status"], "corrupt")

        status, _ = self.request("PUT", f"/api/offline-audio/object/{sha}", wave_bytes(2))
        self.assertEqual(status, 400)
        self.assertEqual(object_path.read_bytes(), wave_bytes(2))
        status, _ = self.request("PUT", f"/api/offline-audio/object/{sha}", good)
        self.assertEqual(status, 200)
        self.assertTrue(self.server_module.learning_audio_object_present(sha, len(good)))
        self.assertEqual(object_path.read_bytes(), good)


if __name__ == "__main__":
    unittest.main()
