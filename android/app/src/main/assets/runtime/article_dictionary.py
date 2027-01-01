"""Read-only article dictionary access for the bundled offline dictionary."""

from __future__ import annotations

import re
import sqlite3
import unicodedata
from contextlib import closing
from pathlib import Path


_WORD = re.compile(r"[A-Za-z]+(?:['’][A-Za-z]+)*(?:-[A-Za-z]+)*")
_POS = re.compile(r"^\s*((?:pron|vt|vi|adj|adv|prep|conj|interj|aux|abbr|det|art|num|n|v|int|a|pl)\.)\s*", re.I)
_CHUNK = 700


def normalize_word(value: object) -> str:
    return unicodedata.normalize("NFKC", str(value or "")).strip().replace("’", "'").casefold()


def brief_translation(value: object, max_chars: int = 180) -> str:
    text = str(value or "").replace("\\n", "\n").replace("\\r", "").strip()
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    result = "；".join(lines[:2])
    return result if len(result) <= max_chars else result[: max_chars - 1].rstrip() + "…"


class ArticleDictionary:
    """Queries ECDICT plus the local Wiktionary-derived learner definitions."""

    def __init__(self, database: str | Path | None):
        self.database = Path(database).expanduser() if database else None

    def _connect(self) -> sqlite3.Connection:
        if not self.database or not self.database.is_file():
            raise FileNotFoundError("离线文章词典文件未找到")
        db = sqlite3.connect(self.database.resolve().as_uri() + "?mode=ro", uri=True, timeout=5)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA query_only=ON")
        return db

    @staticmethod
    def _entry(row: sqlite3.Row, requested: str, match_type: str, form_lemmas: list[str] | None = None) -> dict:
        translation = str(row["translation"] or "").strip()
        match = _POS.match(translation)
        pos = match.group(1) if match else ""
        return {
            "word_key": requested,
            "word": str(row["word"] or requested),
            "lemma": str(row["word"] or requested),
            "meaning": brief_translation(translation),
            "translation": translation,
            "pos": pos,
            "definition": str(row["definition"] or "").strip(),
            "learner_definition": str(row["learner_definition"] or "").strip(),
            "form_lemmas": list(dict.fromkeys(form_lemmas or [])),
            "match_type": match_type,
            "found": bool(translation or row["definition"] or row["learner_definition"]),
        }

    @staticmethod
    def _select_words(db: sqlite3.Connection, words: list[str]) -> dict[str, sqlite3.Row]:
        found: dict[str, sqlite3.Row] = {}
        for start in range(0, len(words), _CHUNK):
            chunk = words[start : start + _CHUNK]
            if not chunk:
                continue
            marks = ",".join("?" for _ in chunk)
            for row in db.execute(
                f"SELECT word,translation,definition,learner_definition FROM en_words WHERE word IN ({marks}) COLLATE NOCASE",
                chunk,
            ):
                found[normalize_word(row["word"])] = row
        return found

    def lookup_many(self, words: list[object] | tuple[object, ...]) -> dict[str, dict]:
        keys = list(dict.fromkeys(normalize_word(value) for value in words if normalize_word(value)))
        if not keys:
            return {}
        try:
            with closing(self._connect()) as db:
                exact = self._select_words(db, keys)
                form_to_lemmas: dict[str, list[str]] = {}
                for start in range(0, len(keys), _CHUNK):
                    chunk = keys[start : start + _CHUNK]
                    marks = ",".join("?" for _ in chunk)
                    for row in db.execute(f"SELECT form,lemma FROM en_forms WHERE form IN ({marks}) COLLATE NOCASE", chunk):
                        form_to_lemmas.setdefault(normalize_word(row["form"]), []).append(normalize_word(row["lemma"]))
                missing_lemmas = list(dict.fromkeys(
                    lemma for key in keys if key not in exact for lemma in form_to_lemmas.get(key, [])
                ))
                lemma_rows = self._select_words(db, missing_lemmas)
                result = {}
                for key in keys:
                    row = exact.get(key)
                    match_type = "exact"
                    if row is None:
                        candidates = form_to_lemmas.get(key, [])
                        row = next((lemma_rows.get(lemma) for lemma in candidates if lemma_rows.get(lemma)), None)
                        match_type = "form" if row is not None else "missing"
                    if row is None:
                        result[key] = {"word_key": key, "word": key, "lemma": key, "meaning": "", "translation": "", "pos": "", "definition": "", "learner_definition": "", "form_lemmas": form_to_lemmas.get(key, []), "match_type": "missing", "found": False}
                    else:
                        result[key] = self._entry(row, key, match_type, form_to_lemmas.get(key, []))
                return result
        except (OSError, sqlite3.Error) as error:
            print("[文章离线词典读取提示]", error)
            return {key: {"word_key": key, "word": key, "lemma": key, "meaning": "", "translation": "", "pos": "", "definition": "", "learner_definition": "", "form_lemmas": [], "match_type": "missing", "found": False} for key in keys}

    def lookup(self, word: object, context: object = "") -> dict:
        key = normalize_word(word)
        entry = self.lookup_many([key]).get(key, {})
        phrase = self._lookup_phrase(str(context or ""), key, entry.get("lemma", key)) if key else None
        return {"word": key, "found": bool(entry.get("found")), "entry": entry, "phrase": phrase}

    def _lookup_phrase(self, context: str, key: str, lemma: str) -> dict | None:
        tokens = [match.group(0) for match in _WORD.finditer(context[:1200])]
        if len(tokens) < 2:
            return None
        key, lemma = normalize_word(key), normalize_word(lemma)
        positions = [i for i, token in enumerate(tokens) if normalize_word(token) in {key, lemma}]
        candidates: list[str] = []
        for index in positions:
            for size in range(min(8, len(tokens)), 1, -1):
                first = max(0, index - size + 1)
                last = min(index, len(tokens) - size)
                for start in range(last, first - 1, -1):
                    words = tokens[start : start + size]
                    target = index - start
                    words[target] = lemma
                    phrase = normalize_word(" ".join(words))
                    if phrase != key and phrase not in candidates:
                        candidates.append(phrase)
        if not candidates:
            return None
        try:
            with closing(self._connect()) as db:
                rows = self._select_words(db, candidates)
            for phrase in candidates:
                row = rows.get(phrase)
                if row and row["translation"]:
                    item = self._entry(row, phrase, "phrase")
                    item["phrase"] = phrase
                    return item
        except (OSError, sqlite3.Error) as error:
            print("[文章短语词典读取提示]", error)
        return None

    def status(self) -> dict:
        if not self.database or not self.database.is_file():
            return {"ready": False, "source": "bundled-offline-dictionary", "error": "离线文章词典文件未找到"}
        try:
            with closing(self._connect()) as db:
                words = int(db.execute("SELECT COUNT(*) FROM en_words").fetchone()[0])
                forms = int(db.execute("SELECT COUNT(*) FROM en_forms").fetchone()[0])
                return {"ready": words > 0, "source": "ECDICT + Simple English Wiktionary learner definitions", "words": words, "forms": forms, "bytes": self.database.stat().st_size}
        except (OSError, sqlite3.Error) as error:
            return {"ready": False, "source": "bundled-offline-dictionary", "error": str(error)}
