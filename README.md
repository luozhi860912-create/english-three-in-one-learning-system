# English Three-in-One Learning System

Windows local web application and Android companion source for vocabulary, bilingual article listening, spelling practice, and learning progress.

## What is included

- `windows/`: the local Python HTTP service, browser interface, Windows speech helper, launcher, and an example configuration.
- `android/`: Android app source, the embedded browser interface and service, Gradle configuration, and licensed Sherpa-ONNX native runtime libraries.
- `scripts/sync-learning-progress-over-usb.ps1`: a USB/ADB helper for merging learning progress between a Windows instance and the Android app.

Both applications use local storage. The learning interface supports separate listening and spelling ratings, vocabulary and article study tasks, sentence context, playback controls, and independent English and Chinese playback speed settings. Android playback uses a foreground media service and MediaSession.

## Data and assets are intentionally excluded

This repository contains source code and build configuration. It does not contain the word databases, article text and indexes, personal learning records, backups, logs, APKs, or offline speech model weights. These assets can be several gigabytes and may have their own distribution terms. No learning records are included.

The Android app source expects separately supplied dictionary chunks, article assets and manifest, and compatible voice model files under `android/app/src/main/assets/`. Without those assets, a build is not a complete offline learning app and the related screens or voice engines may have no content. The public source repository does not fetch or recreate those private datasets.

## Shared subtitle learning packages

The downloader, translator, and learner now share the version 1 manifest in `learning_asset_protocol.py`. Set `ENGLISH_LEARNING_ROOT` to the same local folder in each process, or use the ignored `learning_root.local.json` in the Windows project folder. The downloader can copy completed SRT files to `inbox`; the translator validates cue IDs and timestamps and writes bilingual `cues.jsonl`, `units.jsonl`, and FTTS into `ready`; the learner lists verified ready packages in the task page at `/api/learning-assets` and imports one with `POST /api/import-learning-asset`. Import creates a normal article study pack in the existing learning database. It does not alter existing schema, progress, ratings, or sync records.

Source audio is marked unknown/unverified unless separately confirmed. These first-stage subtitle packages are ready for reading and do not claim that original English listening is available. Android receives the imported learning task and its progress through the existing USB JSON sync; subtitle package media is not embedded in progress JSON.

## Windows quick start

1. Install Python 3.11 or newer.
2. Copy `windows/config.example.json` to `windows/config.json` and set paths to your locally held dictionary database and article index/source.
3. Run `windows/启动英语三合一学习系统.bat`, or open a terminal in `windows/` and run `py -3.11 server.py`.
4. Open `http://127.0.0.1:8790/`.

The service creates local learning storage in `windows/data/`. Configure only datasets you are authorized to use. `config.json`, the database, and runtime exports are ignored by Git.

## Android source

Open `android/` in Android Studio with JDK 17, Android SDK 36, and Python 3.11 available to Chaquopy. The project uses Android Gradle Plugin 8.13.0 and Chaquopy 17.2.0. If Chaquopy cannot locate Python automatically, set the Gradle property `pythonExecutable` or environment variable `PYTHON_EXECUTABLE` to the Python 3.11 executable path.

Available voice flavors are `kokoro` and `kitten`. Example tasks are `:app:assembleKokoroDebug` and `:app:assembleKittenDebug`. The source tree has no Gradle wrapper; use Android Studio or a compatible Gradle 8.13 installation. A full offline build also needs the separately supplied data and model assets described above.

## USB progress sync

Start the Windows service, connect and authorize the Android device over USB, then run `scripts/sync-learning-progress-over-usb.ps1` in PowerShell. The script discovers ADB from the standard Android SDK location or `PATH`; it writes pre-sync and merged JSON files under `windows/exports/USB同步备份/`. Keep those files private. The script does not send data to a network service.

## Privacy and licensing

Do not commit local `config.json`, databases, backups, model files, credentials, or exported progress. Review the asset licenses before adding any external data. Third-party Android notices and licenses included with the source are under `android/app/src/main/assets/licenses/`. This project does not yet declare a project-wide reuse license; public visibility alone does not grant permission to redistribute the code.


## V5.2 离线预生成音频

Windows 可为文章任务和词库任务建立可续跑的本地 WAV 生成队列；任务、内容哈希和校验信息保存在本机数据目录。USB 同步脚本通过 ADB 转发把已准备音频增量写入 Android 私有 learning-audio 目录，播放器使用前台媒体服务与现有音频焦点/通知控制连续播放。词库、文章、记忆数据库和音频库不随源码提交。
