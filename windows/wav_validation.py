"""Small, strict RIFF/WAVE structure checks for generated TTS cache files."""

from __future__ import annotations

import struct
from pathlib import Path


def is_valid_wave_file(path: str | Path) -> bool:
    try:
        file_path = Path(path)
        file_size = file_path.stat().st_size
        if file_size < 44:
            return False
        with file_path.open("rb") as stream:
            header = stream.read(12)
            if len(header) != 12 or header[:4] != b"RIFF" or header[8:12] != b"WAVE":
                return False
            riff_end = 8 + struct.unpack_from("<I", header, 4)[0]
            if riff_end != file_size or riff_end < 44:
                return False

            offset = 12
            format_info = None
            data_size = 0
            while offset + 8 <= riff_end:
                stream.seek(offset)
                chunk_header = stream.read(8)
                if len(chunk_header) != 8:
                    return False
                chunk_id = chunk_header[:4]
                chunk_size = struct.unpack_from("<I", chunk_header, 4)[0]
                payload_start = offset + 8
                payload_end = payload_start + chunk_size
                padded_end = payload_end + (chunk_size & 1)
                if payload_end > riff_end or padded_end > riff_end:
                    return False
                if chunk_id == b"fmt ":
                    if chunk_size < 16:
                        return False
                    stream.seek(payload_start)
                    raw_format = stream.read(16)
                    if len(raw_format) != 16:
                        return False
                    audio_format, channels, sample_rate, byte_rate, block_align, bits = struct.unpack("<HHIIHH", raw_format)
                    if audio_format not in (1, 3, 0xFFFE) or not 1 <= channels <= 8:
                        return False
                    if not 4_000 <= sample_rate <= 384_000 or not 1 <= bits <= 64 or block_align <= 0 or byte_rate <= 0:
                        return False
                    format_info = (audio_format, block_align)
                elif chunk_id == b"data":
                    data_size = chunk_size
                offset = padded_end

            if offset != riff_end or format_info is None or data_size <= 0:
                return False
            audio_format, block_align = format_info
            return audio_format not in (1, 3) or data_size % block_align == 0
    except (OSError, ValueError, struct.error):
        return False
