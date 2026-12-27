# Windows application

This folder contains the local Python service and web frontend. The service reads user-supplied dictionary/article sources from `config.json` and stores personal progress in `data/learning.sqlite3`.

## Run

1. Copy `config.example.json` to `config.json`.
2. Set `word_database`, `fish_manifest`, and `fish_source_root` to local source files/directories.
3. Run `启动英语三合一学习系统.bat`, or use `py -3.11 server.py` from this folder.
4. Visit `http://127.0.0.1:8790/`.

Python 3.11+ is recommended. The checked-in source has no word/article databases. Windows speech uses the built-in `System.Speech` synthesis API and available installed voices.
