from __future__ import annotations

import hashlib
import io
import json
import os
import re
import stat
import threading
import time
import unicodedata
import wave
from pathlib import Path
from typing import Callable


QUEUE_SCHEMA_VERSION = 1
VOICE_PROFILE = "windows-installed-system-voice-v1"
MAX_QUEUE_ITEMS = 20_000
MAX_TEXT_CHARS = 1_200
MAX_AUDIO_BYTES = 100 * 1024 * 1024
_SAFE_ID = re.compile(r"q-[0-9a-f]{28}\Z")
_SAFE_SHA = re.compile(r"[0-9a-f]{64}\Z")


def _canonical_json(value: object) -> bytes:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def _digest(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def _digest_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def _atomic_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f".{path.name}.{threading.get_ident()}.part")
    raw = json.dumps(value, ensure_ascii=False, indent=2).encode("utf-8") + b"\n"
    with temporary.open("wb") as stream:
        stream.write(raw)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temporary, path)


def _wav_duration_ms(raw: bytes) -> int:
    try:
        with wave.open(io.BytesIO(raw), "rb") as stream:
            frames = stream.getnframes()
            rate = stream.getframerate()
            if frames <= 0 or rate <= 0:
                raise ValueError("语音文件没有有效音频帧")
            return round(frames * 1000 / rate)
    except (wave.Error, EOFError) as error:
        raise ValueError("本机语音输出不是可解码的 WAV") from error


class OfflineAudioManager:
    """Durable, content-addressed PC audio preparation for selected study queues."""

    def __init__(self, root: Path, synthesize: Callable[[str, str, float], bytes]):
        self.root = Path(root).resolve()
        self.synthesize = synthesize
        self.audio_dir = self.root / "audio"
        self.request_dir = self.audio_dir / "requests"
        self.job_dir = self.root / "local_db" / "audio_jobs"
        self.queue_dir = self.root / "mobile_exports"
        self._lock = threading.RLock()
        self._worker_lock = threading.Lock()
        self._threads: dict[str, threading.Thread] = {}

    def _checked_dir(self, path: Path) -> Path:
        candidate = Path(os.path.abspath(path))
        try:
            relative = candidate.relative_to(self.root)
        except ValueError as error:
            raise ValueError("离线音频路径超出素材库") from error
        if not self.root.exists():
            self.root.mkdir(parents=True, exist_ok=True)
        root_info = self.root.lstat()
        if not stat.S_ISDIR(root_info.st_mode) or stat.S_ISLNK(root_info.st_mode) or getattr(root_info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400):
            raise ValueError("离线音频素材库根目录不能是链接或非目录")
        cursor = self.root
        for part in relative.parts:
            cursor = cursor / part
            if not cursor.exists():
                try:
                    cursor.mkdir()
                except FileExistsError:
                    pass
            info = cursor.lstat()
            if not stat.S_ISDIR(info.st_mode) or stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400):
                raise ValueError("离线音频目录不能包含符号链接或 junction")
        resolved = candidate.resolve()
        if resolved != candidate:
            raise ValueError("离线音频目录路径不能经过链接重解析")
        return resolved

    def _checked_file(self, path: Path) -> bool:
        try:
            self._checked_dir(path.parent)
            info = path.lstat()
            return stat.S_ISREG(info.st_mode) and not (getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400))
        except (OSError, ValueError):
            return False

    def _job_path(self, job_id: str) -> Path:
        if not _SAFE_ID.fullmatch(str(job_id)):
            raise ValueError("音频任务 ID 不正确")
        return self.job_dir / f"{job_id}.json"

    def _queue_path(self, queue_id: str) -> Path:
        if not _SAFE_ID.fullmatch(str(queue_id)):
            raise ValueError("离线队列 ID 不正确")
        return self.queue_dir / queue_id / "queue.json"

    def _object_path(self, sha256: str) -> Path:
        if not _SAFE_SHA.fullmatch(str(sha256)):
            raise ValueError("音频 SHA-256 不正确")
        return self.audio_dir / f"{sha256}.wav"

    def _valid_object(self, sha256: str, expected_bytes: int | None = None) -> bool:
        try:
            path = self._object_path(sha256)
            if not self._checked_file(path):
                return False
            if expected_bytes is not None and path.stat().st_size != int(expected_bytes):
                return False
            return _digest_file(path) == sha256
        except (OSError, ValueError, TypeError):
            return False

    def _object_metadata_valid(self, sha256: str, expected_bytes: int | None = None) -> bool:
        try:
            path = self._object_path(sha256)
            if not self._checked_file(path):
                return False
            size = path.stat().st_size
            return 44 <= size <= MAX_AUDIO_BYTES and (expected_bytes is None or size == int(expected_bytes))
        except (OSError, ValueError, TypeError):
            return False

    def _normalize_items(self, items: list[dict]) -> list[dict]:
        if not isinstance(items, list) or not items or len(items) > MAX_QUEUE_ITEMS:
            raise ValueError("待生成音频项目数不正确")
        normalized = []
        seen = set()
        for raw in items:
            if not isinstance(raw, dict):
                raise ValueError("音频队列项目格式不正确")
            item_id = str(raw.get("item_id") or "").strip()
            text = str(raw.get("text") or "").strip()
            language = str(raw.get("language") or "").strip().lower()
            if not item_id or len(item_id) > 400 or item_id in seen:
                raise ValueError("音频项目 ID 为空、重复或过长")
            if language not in {"en", "zh"} or not text or len(text) > MAX_TEXT_CHARS:
                raise ValueError("音频项目的语言或文字不正确")
            seen.add(item_id)
            rate = raw.get("rate", 1.0)
            try:
                rate = max(0.55, min(1.35, float(rate)))
            except (TypeError, ValueError):
                rate = 1.0
            normalized_text = " ".join(unicodedata.normalize("NFKC", text).split())
            request_key = _digest(_canonical_json({
                "text": normalized_text,
                "language": language,
                "voice_profile": VOICE_PROFILE,
                "rate": round(rate, 3),
            }))
            normalized.append({
                "item_id": item_id,
                "unit_id": str(raw.get("unit_id") or "")[:400],
                "article_id": str(raw.get("article_id") or "")[:400],
                "word_key": str(raw.get("word_key") or "")[:300],
                "type": str(raw.get("type") or "sentence")[:80],
                "language": language,
                "text": text,
                "rate": rate,
                "request_key": request_key,
                "status": "pending",
                "audio_sha256": "",
                "bytes": 0,
                "duration_ms": 0,
                "error": "",
            })
        return normalized

    def prepare(self, metadata: dict, items: list[dict]) -> dict:
        if not isinstance(metadata, dict):
            raise ValueError("任务信息格式不正确")
        normalized = self._normalize_items(items)
        fingerprint_data = {
            "task_kind": str(metadata.get("task_kind") or "article"),
            "task_id": str(metadata.get("task_id") or ""),
            "revision": str(metadata.get("revision") or "1"),
            "items": [(item["item_id"], item["request_key"]) for item in normalized],
        }
        queue_id = "q-" + _digest(_canonical_json(fingerprint_data))[:28]
        path = self._job_path(queue_id)
        with self._lock:
            current = self._threads.get(queue_id)
            if current is not None and current.is_alive():
                return self.get_job(queue_id)
            existing_queue = self._queue_path(queue_id)
            if self._checked_file(existing_queue):
                try:
                    queue = json.loads(existing_queue.read_text(encoding="utf-8"))
                    all_ok = queue.get("ready") is True and all(
                        self._valid_object(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0)))
                        for item in queue.get("items", [])
                    )
                    if all_ok:
                        return {"job_id": queue_id, "queue_id": queue_id, "status": "ready", "total": len(queue.get("items", [])), "done": len(queue.get("items", [])), "cached": len(queue.get("items", [])), "failed": 0, "bytes": int(queue.get("total_bytes", 0))}
                except (OSError, ValueError, TypeError):
                    pass
            prior = {}
            if self._checked_file(path):
                try:
                    prior = json.loads(path.read_text(encoding="utf-8"))
                except (OSError, ValueError):
                    prior = {}
            if prior.get("status") in {"queued", "running", "cancelling"} and (prior.get("cancel_requested") or prior.get("status") == "cancelling"):
                return self.get_job(queue_id)
            previous = {str(item.get("item_id")): item for item in prior.get("items", []) if isinstance(item, dict)}
            for item in normalized:
                old = previous.get(item["item_id"], {})
                if old.get("request_key") == item["request_key"] and self._valid_object(str(old.get("audio_sha256") or ""), int(old.get("bytes", 0) or 0)):
                    item.update({"status": "ready", "audio_sha256": old["audio_sha256"], "bytes": int(old["bytes"]), "duration_ms": int(old.get("duration_ms", 0)), "error": ""})
            job = {
                "schema_version": 1,
                "job_id": queue_id,
                "queue_id": queue_id,
                "fingerprint": _digest(_canonical_json(fingerprint_data)),
                "metadata": {
                    "task_kind": fingerprint_data["task_kind"],
                    "task_id": fingerprint_data["task_id"],
                    "revision": fingerprint_data["revision"],
                    "title": str(metadata.get("title") or "学习队列")[:300],
                    "article_id": str(metadata.get("article_id") or "")[:400],
                },
                "status": "queued",
                "cancel_requested": False,
                "created_at": str(prior.get("created_at") or time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())),
                "updated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                "items": normalized,
            }
            _atomic_json(path, job)
            self._start_locked(queue_id)
            return self.get_job(queue_id)

    def _start_locked(self, job_id: str) -> None:
        current = self._threads.get(job_id)
        if current is not None and current.is_alive():
            return
        thread = threading.Thread(target=self._run, args=(job_id,), name=f"offline-audio-{job_id[-8:]}", daemon=True)
        self._threads[job_id] = thread
        thread.start()

    def _write_job(self, job: dict) -> None:
        job["updated_at"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        _atomic_json(self._job_path(job["job_id"]), job)

    def _cached_request(self, request_key: str) -> dict | None:
        if not _SAFE_SHA.fullmatch(request_key):
            return None
        path = self.request_dir / f"{request_key}.json"
        try:
            self._checked_dir(self.request_dir)
            if not self._checked_file(path):
                return None
            value = json.loads(path.read_text(encoding="utf-8"))
            sha = str(value.get("audio_sha256") or "")
            size = int(value.get("bytes", 0))
            if self._valid_object(sha, size):
                return {"audio_sha256": sha, "bytes": size, "duration_ms": int(value.get("duration_ms", 0))}
        except (OSError, ValueError, TypeError):
            return None
        return None

    def _save_audio(self, raw: bytes) -> dict:
        if not isinstance(raw, (bytes, bytearray)) or not 44 <= len(raw) <= MAX_AUDIO_BYTES:
            raise ValueError("生成音频为空或超过 100 MB")
        data = bytes(raw)
        duration_ms = _wav_duration_ms(data)
        sha = _digest(data)
        destination = self._object_path(sha)
        self._checked_dir(self.audio_dir)
        if destination.exists():
            if self._valid_object(sha, len(data)):
                return {"audio_sha256": sha, "bytes": len(data), "duration_ms": duration_ms}
        temporary = destination.with_name(f".{sha}.{threading.get_ident()}.{time.time_ns()}.part")
        try:
            with temporary.open("wb") as stream:
                stream.write(data)
                stream.flush()
                os.fsync(stream.fileno())
            if temporary.stat().st_size != len(data) or _digest_file(temporary) != sha:
                raise ValueError("音频对象临时文件校验失败")
            os.replace(temporary, destination)
        finally:
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass
        return {"audio_sha256": sha, "bytes": len(data), "duration_ms": duration_ms}

    def _run(self, job_id: str) -> None:
        with self._worker_lock:
            try:
                with self._lock:
                    job = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                    if job.get("cancel_requested"):
                        job["status"] = "cancelled"
                        self._write_job(job)
                        return
                    job["status"] = "running"
                    self._write_job(job)
                for index, item in enumerate(job.get("items", [])):
                    with self._lock:
                        latest = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                        if latest.get("cancel_requested"):
                            latest["status"] = "cancelled"
                            self._write_job(latest)
                            return
                        item = latest["items"][index]
                    if item.get("status") == "ready" and self._valid_object(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0) or 0)):
                        continue
                    cached = self._cached_request(str(item.get("request_key") or ""))
                    try:
                        if cached:
                            item.update(cached, status="ready", error="")
                        else:
                            raw = self.synthesize(str(item["text"]), str(item["language"]), float(item["rate"]))
                            saved = self._save_audio(raw)
                            item.update(saved, status="ready", error="")
                            self._checked_dir(self.request_dir)
                            _atomic_json(self.request_dir / f"{item['request_key']}.json", {"audio_sha256": item["audio_sha256"], "bytes": item["bytes"], "duration_ms": item["duration_ms"], "voice_profile": VOICE_PROFILE})
                    except Exception as error:
                        item.update(status="failed", audio_sha256="", bytes=0, duration_ms=0, error=(str(error) or type(error).__name__)[:300])
                    # Re-read after synthesis so a concurrent cancel request is not overwritten.
                    with self._lock:
                        latest = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                        if latest.get("cancel_requested"):
                            latest["status"] = "cancelled"
                            self._write_job(latest)
                            return
                        latest["items"][index] = item
                        latest["status"] = "running"
                        self._write_job(latest)
                with self._lock:
                    job = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                    if job.get("cancel_requested"):
                        job["status"] = "cancelled"
                        self._write_job(job)
                        return
                failed = [item for item in job["items"] if item.get("status") != "ready" or not self._valid_object(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0) or 0))]
                if failed:
                    with self._lock:
                        latest = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                        latest["status"] = "cancelled" if latest.get("cancel_requested") else "failed"
                        self._write_job(latest)
                    return
                queue_items = []
                for item in job["items"]:
                    queue_items.append({
                        "item_id": item["item_id"], "unit_id": item["unit_id"], "article_id": item["article_id"],
                        "word_key": item["word_key"], "type": item["type"], "language": item["language"],
                        "audio_sha256": item["audio_sha256"], "bytes": int(item["bytes"]),
                        "duration_ms": int(item["duration_ms"]), "relative_path": f"audio/{item['audio_sha256']}.wav",
                    })
                queue = {
                    "schema_version": QUEUE_SCHEMA_VERSION,
                    "queue_id": job["queue_id"],
                    "task_kind": job["metadata"]["task_kind"],
                    "task_id": job["metadata"]["task_id"],
                    "revision": job["metadata"]["revision"],
                    "title": job["metadata"]["title"],
                    "article_id": job["metadata"].get("article_id", ""),
                    "audio_origin": "windows_offline_tts",
                    "voice_profile": VOICE_PROFILE,
                    "ready": True,
                    "created_at": job["created_at"],
                    "item_count": len(queue_items),
                    "total_bytes": sum(item["bytes"] for item in queue_items),
                    "items": queue_items,
                }
                queue_path = self._queue_path(job["queue_id"])
                self._checked_dir(queue_path.parent)
                with self._lock:
                    latest = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                    if latest.get("cancel_requested"):
                        latest["status"] = "cancelled"
                        self._write_job(latest)
                        return
                    _atomic_json(queue_path, queue)
                    latest["status"] = "ready"
                    self._write_job(latest)
            except Exception as error:
                try:
                    with self._lock:
                        job = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
                        job["status"] = "cancelled" if job.get("cancel_requested") else "failed"
                        if job["status"] != "cancelled":
                            job["fatal_error"] = (str(error) or type(error).__name__)[:300]
                        self._write_job(job)
                except Exception:
                    pass
            finally:
                with self._lock:
                    self._threads.pop(job_id, None)

    def get_job(self, job_id: str) -> dict:
        job = json.loads(self._job_path(job_id).read_text(encoding="utf-8"))
        items = job.get("items", [])
        done = sum(item.get("status") == "ready" and self._object_metadata_valid(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0) or 0)) for item in items)
        failed = sum(item.get("status") == "failed" for item in items)
        return {"job_id": job["job_id"], "queue_id": job["queue_id"], "status": job.get("status", "unknown"), "total": len(items), "done": done, "failed": failed, "bytes": sum(int(item.get("bytes", 0) or 0) for item in items if item.get("status") == "ready"), "error": job.get("fatal_error", ""), "queue_ready": job.get("status") == "ready"}

    def cancel(self, job_id: str) -> dict:
        path = self._job_path(job_id)
        with self._lock:
            if not self._checked_file(path):
                raise FileNotFoundError("音频任务不存在")
            job = json.loads(path.read_text(encoding="utf-8"))
            if job.get("status") in {"ready", "failed", "cancelled"}:
                return self.get_job(job_id)
            job["cancel_requested"] = True
            job["status"] = "cancelling"
            self._write_job(job)
        return self.get_job(job_id)

    def retry(self, job_id: str) -> dict:
        path = self._job_path(job_id)
        with self._lock:
            if not self._checked_file(path):
                raise FileNotFoundError("音频任务不存在")
            job = json.loads(path.read_text(encoding="utf-8"))
            current = self._threads.get(job_id)
            if current is not None and current.is_alive():
                return self.get_job(job_id)
            for item in job.get("items", []):
                if item.get("status") != "ready" or not self._valid_object(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0) or 0)):
                    item.update(status="pending", error="", audio_sha256="", bytes=0, duration_ms=0)
            job["cancel_requested"] = False
            job["status"] = "queued"
            self._write_job(job)
            self._start_locked(job_id)
        return self.get_job(job_id)

    def recover(self) -> int:
        self._checked_dir(self.job_dir)
        recovered = 0
        for path in self.job_dir.glob("q-*.json"):
            job_id = path.stem
            if not _SAFE_ID.fullmatch(job_id):
                continue
            try:
                job = json.loads(path.read_text(encoding="utf-8"))
                if job.get("status") == "cancelling" or job.get("cancel_requested"):
                    job["status"] = "cancelled"
                    self._write_job(job)
                    continue
                if job.get("status") not in {"running", "queued"}:
                    continue
                for item in job.get("items", []):
                    if item.get("status") == "ready" and not self._valid_object(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0) or 0)):
                        item.update(status="pending", audio_sha256="", bytes=0, duration_ms=0)
                job["status"] = "queued"
                job["cancel_requested"] = False
                self._write_job(job)
                with self._lock:
                    self._start_locked(job_id)
                recovered += 1
            except (OSError, ValueError, TypeError):
                continue
        return recovered

    def list_queues(self, task_id: str = "") -> list[dict]:
        result = []
        if not self.queue_dir.is_dir():
            return result
        for queue_path in sorted(self.queue_dir.glob("q-*/queue.json")):
            try:
                queue = json.loads(queue_path.read_text(encoding="utf-8"))
                if queue.get("schema_version") != QUEUE_SCHEMA_VERSION or queue.get("ready") is not True:
                    continue
                if task_id and str(queue.get("task_id")) != task_id:
                    continue
                valid = all(self._object_metadata_valid(str(item.get("audio_sha256") or ""), int(item.get("bytes", 0) or 0)) for item in queue.get("items", []))
                result.append({"queue_id": queue.get("queue_id"), "task_kind": queue.get("task_kind"), "task_id": queue.get("task_id"), "title": queue.get("title"), "article_id": queue.get("article_id", ""), "item_count": len(queue.get("items", [])), "total_bytes": int(queue.get("total_bytes", 0)), "ready": bool(valid)})
            except (OSError, ValueError, TypeError):
                continue
        return result

    def list_jobs(self, task_id: str = "") -> list[dict]:
        result = []
        if not self._checked_dir(self.job_dir).is_dir():
            return result
        for path in sorted(self.job_dir.glob("q-*.json"), key=lambda item: item.stat().st_mtime, reverse=True):
            try:
                if not self._checked_file(path):
                    continue
                job = json.loads(path.read_text(encoding="utf-8"))
                if job.get("schema_version") != 1:
                    continue
                if task_id and str(job.get("metadata", {}).get("task_id")) != task_id:
                    continue
                result.append(self.get_job(str(job.get("job_id") or path.stem)))
                if len(result) >= 20:
                    break
            except (OSError, ValueError, TypeError, KeyError):
                continue
        return result

    def load_queue(self, queue_id: str, verify_objects: bool = True) -> dict:
        path = self._queue_path(queue_id)
        if not self._checked_file(path):
            raise FileNotFoundError("离线播放队列不存在")
        queue = json.loads(path.read_text(encoding="utf-8"))
        if queue.get("schema_version") != QUEUE_SCHEMA_VERSION or queue.get("queue_id") != queue_id or queue.get("ready") is not True:
            raise ValueError("离线播放队列格式或状态不正确")
        items = queue.get("items")
        if not isinstance(items, list) or not items or len(items) > MAX_QUEUE_ITEMS:
            raise ValueError("离线播放队列没有可播放项目")
        if verify_objects:
            for item in items:
                sha = str(item.get("audio_sha256") or "")
                if not self._valid_object(sha, int(item.get("bytes", 0) or 0)):
                    raise ValueError(f"离线音频缺失或校验失败：{sha[:12]}")
        return queue
