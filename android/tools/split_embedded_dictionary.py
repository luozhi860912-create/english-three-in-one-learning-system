from __future__ import annotations

import hashlib
from pathlib import Path
import sys


CHUNK_SIZE = 1_500_000_000
EXPECTED_BYTES = 7_542_034_432


def split(source: Path) -> None:
    if not source.is_file():
        raise FileNotFoundError(source)
    if source.stat().st_size != EXPECTED_BYTES:
        raise ValueError(f"Unexpected dictionary size: {source.stat().st_size}")

    output_dir = Path(__file__).parents[1] / "app" / "src" / "main" / "assets" / "dictionary"
    output_dir.mkdir(parents=True, exist_ok=True)
    chunk_hashes: list[str] = []
    whole = hashlib.sha256()
    index = 0
    with source.open("rb") as incoming:
        while True:
            target = output_dir / f"study.sqlite3.part{index:03d}"
            digest = hashlib.sha256()
            count = 0
            with target.open("wb") as outgoing:
                while count < CHUNK_SIZE:
                    block = incoming.read(min(8 * 1024 * 1024, CHUNK_SIZE - count))
                    if not block:
                        break
                    outgoing.write(block)
                    count += len(block)
                    digest.update(block)
                    whole.update(block)
            if count == 0:
                break
            chunk_hashes.append(f"{target.name}\t{count}\t{digest.hexdigest()}")
            index += 1

    if sum(int(row.split("\t")[1]) for row in chunk_hashes) != EXPECTED_BYTES:
        raise RuntimeError("Chunk lengths do not match the source database.")
    checksum = whole.hexdigest()
    (output_dir / "study.sqlite3.chunks.sha256").write_text(checksum + "\n", encoding="ascii")
    (output_dir / "study.sqlite3.chunks.tsv").write_text("\n".join(chunk_hashes) + "\n", encoding="utf-8")
    print(f"Split {EXPECTED_BYTES:,} bytes into {len(chunk_hashes)} APK assets.")
    print(f"SHA-256 {checksum}")


if __name__ == "__main__":
    path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parents[1] / "tools" / "source-study.sqlite3"
    split(path)
