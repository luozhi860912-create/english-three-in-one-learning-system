import struct
import tempfile
import unittest
import wave
from pathlib import Path

from windows.wav_validation import is_valid_wave_file


def pcm_wave(path: Path, frames: bytes = b"\x00\x00" * 400) -> None:
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(16_000)
        output.writeframes(frames)


class WaveValidationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = Path(self.temp.name) / "speech.wav"
        pcm_wave(self.path)

    def tearDown(self):
        self.temp.cleanup()

    def test_accepts_complete_pcm_wave(self):
        self.assertTrue(is_valid_wave_file(self.path))

    def test_rejects_truncated_wave(self):
        self.path.write_bytes(self.path.read_bytes()[:-16])
        self.assertFalse(is_valid_wave_file(self.path))

    def test_rejects_bad_riff_length(self):
        raw = bytearray(self.path.read_bytes())
        struct.pack_into("<I", raw, 4, len(raw) + 500)
        self.path.write_bytes(raw)
        self.assertFalse(is_valid_wave_file(self.path))

    def test_rejects_empty_audio(self):
        pcm_wave(self.path, b"")
        self.assertFalse(is_valid_wave_file(self.path))

    def test_rejects_non_wave_file_with_large_header(self):
        self.path.write_bytes(b"X" * 1024)
        self.assertFalse(is_valid_wave_file(self.path))


if __name__ == "__main__":
    unittest.main()
