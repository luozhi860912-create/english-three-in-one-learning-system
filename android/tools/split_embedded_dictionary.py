from __future__ import annotations

import argparse
import hashlib
from pathlib import Path

DEFAULT_CHUNK_SIZE = 1_500_000_000


def split(source: Path, output_dir: Path, chunk_size: int) -> None:
    if not source.is_file():
        raise FileNotFoundError(source)
    if chunk_size < 1:
        raise ValueError("chunk_size must be positive")

    output_dir.mkdir(parents=True, exist_ok=True)
    chunk_hashes: list[str] = []
    whole = hashlib.sha256()
    total = 0
    index = 0
    with source.open("rb") as incoming:
        while True:
            target = output_dir / f"study.sqlite3.part{index:03d}"
            digest = hashlib.sha256()
            count = 0
            with target.open("wb") as outgoing:
                while count < chunk_size:
                    block = incoming.read(min(8 * 1024 * 1024, chunk_size - count))
                    if not block:
                        break
                    outgoing.write(block)
                    digest.update(block)
                    whole.update(block)
                    count += len(block)
                    total += len(block)
            if count == 0:
                target.unlink(missing_ok=True)
                break
            chunk_hashes.append(f"{target.name}\t{count}\t{digest.hexdigest()}")
            index += 1

    if total != source.stat().st_size:
        raise RuntimeError("Chunk lengths do not match the source database.")
    (output_dir / "study.sqlite3.chunks.sha256").write_text(whole.hexdigest() + "\n", encoding="ascii")
    (output_dir / "study.sqlite3.chunks.tsv").write_text("\n".join(chunk_hashes) + "\n", encoding="utf-8")
    print(f"Split {total:,} bytes into {len(chunk_hashes)} APK assets.")
    print(f"SHA-256 {whole.hexdigest()}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Split a local SQLite dictionary into Android asset chunks.")
    parser.add_argument("source", type=Path, help="SQLite database supplied separately")
    parser.add_argument("--output", type=Path, default=Path(__file__).parents[1] / "app" / "src" / "main" / "assets" / "dictionary")
    parser.add_argument("--chunk-size", type=int, default=DEFAULT_CHUNK_SIZE)
    args = parser.parse_args()
    split(args.source, args.output, args.chunk_size)
