# MusicVault

<div align="center">
  <img src="download-card.svg" alt="MusicVault Project Stats" width="600">
  <img src="chart.svg" alt="MusicVault Download Growth" width="600">
</div>

Android app plugin for the MusicVault protocol (v1): it receives information to save in the vault from the host app and executes it using yt-dlp (Python runtime via Chaquopy), using the `MusicVault.py` script.

Why this app exists: the host app does not embed the Python/yt-dlp runtime (lighter APK, all ABIs supported, engine updatable independently from the player). Communication happens via the protocol described in [`PROTOCOL.md`](./PROTOCOL.md).

## How it works

```text
Host app (MusicVault activation flag)
|  explicit startForegroundService on ACTION_ENQUEUE
v
VaultService (this app, "dataSync" foreground)
|  serial queue, request validation
v
PythonEngine -> Chaquopy -> MusicVault.py -> yt-dlp
|  format: local setting of this app (Audio/Video)
|  audio: bestaudio/best   video: best[ext=mp4]/best (or separate video+audio remuxed with MediaMuxer, no ffmpeg)
|  outtmpl '%(title)s [%(id)s].%(ext)s'
|  thumbnail .jpg alongside the file
v
App host  <--  explicit broadcasts RESULT_STARTED / RESULT_COMPLETED / RESULT_FAILED
```

File delivery modes:

- **handoff (default with current hosts)**: yt-dlp writes to `data/com.musicvault.app/files/handoff/` (internal storage) and the file is delivered to the host as a `content://` URI (FileProvider + `grantUriPermission`); the host imports it into its own vault folder. The plugin then keeps the file only as a temporary handoff copy and prunes it (1 hour) on the next service start/job; the host owns the imported copy.
- **direct (legacy, no longer requested by the app)**: only if the destination folder indicated by the host is already writable (e.g. "All files" granted manually in system settings) yt-dlp writes directly there and the host receives the filenames. Without that permission the plugin degrades automatically to handoff, which is contract-compliant: hosts must always be able to import via `file_uri`.

The app **no longer asks for the "All files" permission**: the host stores its own copy, so handoff is the normal path. Requests rejected by the plugin (invalid protocol/URL, missing fields) are answered with `RESULT_FAILED` using the received `request_id`, and jobs interrupted by a process kill are reconciled as `FAILED` on the next service start, so the host never remains stuck in `QUEUED`.
