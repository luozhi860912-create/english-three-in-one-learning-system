import sqlite3
import tempfile
import unittest
from pathlib import Path

from windows.article_dictionary import ArticleDictionary, normalize_word


class ArticleDictionaryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = Path(self.temp.name) / "dictionary.db"
        db = sqlite3.connect(self.path)
        try:
            db.executescript(
                """
                CREATE TABLE en_words(
                    word TEXT PRIMARY KEY COLLATE NOCASE,
                    translation TEXT,
                    definition TEXT,
                    learner_definition TEXT
                );
                CREATE TABLE en_forms(form TEXT PRIMARY KEY COLLATE NOCASE, lemma TEXT);
                INSERT INTO en_words VALUES
                    ('bank','n. 银行\\n河岸','the land along a river','a financial institution'),
                    ('go','vi. 去','to move','to travel'),
                    ('look forward to','期待；盼望','to anticipate with pleasure','to await eagerly');
                INSERT INTO en_forms VALUES('went','go'),('going','go');
                """
            )
            db.commit()
        finally:
            db.close()
        self.dictionary = ArticleDictionary(self.path)

    def tearDown(self):
        self.temp.cleanup()

    def test_normalizes_unicode_apostrophe_and_case(self):
        self.assertEqual(normalize_word("  DON’T  "), "don't")

    def test_exact_entry_preserves_full_translation_and_definition(self):
        item = self.dictionary.lookup_many(["BANK"])["bank"]
        self.assertTrue(item["found"])
        self.assertEqual(item["pos"], "n.")
        self.assertIn("银行", item["translation"])
        self.assertEqual(item["definition"], "the land along a river")
        self.assertEqual(item["learner_definition"], "a financial institution")

    def test_inflected_form_resolves_lemma(self):
        item = self.dictionary.lookup_many(["went"])["went"]
        self.assertEqual(item["match_type"], "form")
        self.assertEqual(item["lemma"], "go")
        self.assertIn("去", item["translation"])

    def test_phrase_is_selected_from_context(self):
        result = self.dictionary.lookup("forward", "I look forward to hearing from you.")
        self.assertEqual(result["phrase"]["phrase"], "look forward to")
        self.assertIn("期待", result["phrase"]["translation"])

    def test_missing_entry_is_explicit(self):
        item = self.dictionary.lookup_many(["not-in-this-test-dictionary"])["not-in-this-test-dictionary"]
        self.assertFalse(item["found"])
        self.assertEqual(item["match_type"], "missing")

    def test_status_reads_only_dictionary_metadata(self):
        status = self.dictionary.status()
        self.assertTrue(status["ready"])
        self.assertEqual(status["words"], 3)
        self.assertEqual(status["forms"], 2)


if __name__ == "__main__":
    unittest.main()
