# MusicVault desktop plugin

Desktop counterpart of the Android MusicVault plugin. It exposes the same
protocol v1 semantics (`enqueue` / `cancel`, `request_id`, `started` /
`progress` / `completed` / `failed`) over a line-delimited JSON sidecar
protocol (stdin/stdout) and reuses the same `MusicVault.py` yt-dlp engine.

## Requirements

- Python 3.9+ with `yt-dlp` installed (`pip install -r requirements.txt`)
- `ffmpeg` in `PATH` only for video downloads that require merging separate
  video/audio streams (on Android this is done by `MediaMuxer`).

## Files

- `musicvault_desktop.py` — sidecar process (NDJSON protocol v1)
- `plugin.json` — desktop plugin manifest read by the host desktop application
- `config.json` — local plugin configuration (`format`: `audio` or `video`,
  same role as the Audio/Video setting inside the Android app)
- `requirements.txt` — Python dependency (`yt-dlp`)

## Running from the repository

```bash
pip install -r desktop/requirements.txt
python desktop/musicvault_desktop.py
```

The script finds `MusicVault.py` in `app/src/main/python/MusicVault.py`
(repository layout) or next to itself (installed plugin layout).

## Installing in a desktop host application

The host application discovers plugins in its plugin directory (for example
`<host-data-dir>/plugins/<id>/`) by reading `plugin.json`. You can:

1. use the host application's plugin manager (typically **Settings → Plugins**)
   and choose **Install from folder** pointing at this `desktop/` directory (or
   **Install from ZIP** with a zip containing its contents). The installer
   copies `MusicVault.py` next to the sidecar automatically (`engine` field
   in `plugin.json`);
2. or copy the files manually:

```text
<host-data-dir>/plugins/musicvault/
  plugin.json
  musicvault_desktop.py
  config.json
  MusicVault.py
```

The installed sidecar needs `yt-dlp` available to the Python interpreter used
by the host application (`python3` / `python` / `py -3` on Windows). To use a
specific interpreter, add `"interpreter": "/path/to/python"` to `plugin.json`.

## Protocol (NDJSON, one JSON object per line)

Host → plugin:

```json
{"op":"enqueue","protocol_version":1,"request_id":"<uuid>","song_id":"<id>",
 "url":"https://youtube.com/watch?v=...","title":"...","artist":"...",
 "output_dir":"<host-staging-dir>/musicvault/<request_id>",
 "target_dir":"<host-data-dir>/MusicVault","delivery":"handoff"}
{"op":"cancel","song_id":"<id>"}
```

Plugin → host:

```json
{"event":"started","protocol_version":1,"request_id":"...","song_id":"..."}
{"event":"progress","protocol_version":1,"request_id":"...","song_id":"...","progress":50}
{"event":"completed","protocol_version":1,"request_id":"...","song_id":"...",
 "result_title":"...","result_artist":"...","duration_seconds":123,
 "file_path":"/abs/path/file.m4a","file_name":"file.m4a",
 "thumbnail_path":"/abs/path/file.jpg","thumbnail_file_name":"file.jpg"}
{"event":"failed","protocol_version":1,"request_id":"...","song_id":"...",
 "error_message":"..."}
```

The host imports `file_path` / `thumbnail_path` into its own vault folder and
cleans up `output_dir`; `content://` / FileProvider handoff is not needed on
desktop.

## Packaging

To distribute the plugin as a ZIP for a host application's plugin catalog /
"Install from ZIP", include the contents of this directory **plus**
`MusicVault.py` (copied from `app/src/main/python/MusicVault.py`) at the ZIP
root:

```text
plugin.json
musicvault_desktop.py
MusicVault.py
config.json
requirements.txt
```

Use the reproducible build script (fixed timestamps and entry order, so the
SHA-256 is stable and can be pinned in the host application's plugin catalog
manifest):

```bash
python desktop/package_release.py
# -> desktop/dist/MusicVault-desktop-<version>.zip (prints size and SHA-256)
```

The release workflow runs the same script and attaches the ZIP to the GitHub
Release as `MusicVault-desktop-<version>.zip`.

A packaged executable (`executable` field in `plugin.json`, e.g. built with
PyInstaller) can be used instead of `script`; the host application will launch
it directly without needing a system Python.
