# Offline article dictionary

The article reader, article listening page, and article study tasks use the
read-only `ArticleDictionary` adapter. Vocabulary study continues to use the
existing learning lexicon and its stored examples.

The adapter looks for `article_dictionary` in `config.json`, then for the local
dictionary asset under `android/app/src/main/assets/dictionary/offline.db`.
Android copies that bundled file to the app-private
`files/dictionary/offline-v3.db` location before starting its Python service.
The database is intentionally excluded from Git; it is a large third-party
reference resource and is supplied separately in full local builds.

The bundled database contains ECDICT entries, HanDeDict material, and Simple
English Wiktionary-derived learner definitions. Keep the accompanying
`ECDICT-LICENSE.txt` and `THIRD_PARTY_NOTICES.txt` with the resource when
distributing it. Article lookups are read-only and never update vocabulary
ratings, task records, or saved reading positions.
