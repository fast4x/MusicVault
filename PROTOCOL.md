# MusicVault - Protocol v1

Interoperability specification between a **host app** (client) and an external **plugin app**. Reference implementation: **MusicVault** (package `com.musicvault.app`).

Anyone can implement a compatible plugin by complying with this specification.

## 1. Principles

- **Discoverability**: the plugin declares an exported Service with an intent filter on the action `com.musicvault.action.ENQUEUE`; the host detects it with `queryIntentServices` (requires the user/app to declare `<queries>`).
- **Invocation**: the host invokes the plugin with explicit `startForegroundService()`/`startService()` (`setClassName(package, serviceClass)`) while it is in the foreground: no "foreground starter" requirement for the plugin.
- **Callback**: the plugin responds with explicit broadcasts (`setPackage(callback_package)`) to an exported manifest receiver of the host. Do not use implicit broadcasts (Android O+ does not deliver them to manifest receivers).
- **Configuration in the plugin**: the output format (audio/video) is a local setting of the plugin, NOT a request field. The host only shows the enable/disable flag.
- **Minimum recommended security for the plugin**: exported service = valid `protocol_version >= 1`, non-empty `request_id`, `song_id`, `callback_package`, `url` ONLY https. Do not blindly trust the caller.

## 2. Host app -> plugin requests

### 2.1 `ACTION_ENQUEUE` = `com.musicvault.action.ENQUEUE`

Started with `Context.startForegroundService(intent)`. The plugin MUST call `startForeground()` within 5 seconds (foregroundServiceType `dataSync`).

| Extra | Type | Required | Meaning |
|---|---|---|---|
| `protocol_version` | int | yes | Protocol version of the sender |
| `request_id` | String | yes | Request UUID, echoed in responses |
| `song_id` | String | yes | Song/video ID (host mediaId, YouTube videoId) |
| `url` | String | yes | https URL of the page (e.g. `https://youtube.com/watch?v=ID`) |
| `title` | String | no | Title known to the host (fallback to actual metadata) |
| `artist` | String | no | Artist known to the host |
| `target_dir` | String | no | Absolute path of the vault folder (informational in handoff) |
| `target_uri` | String | no | SAF `content://` URI of the vault folder (informational) |
| `delivery` | String | no | `direct` (default) or `handoff` |
| `callback_package` | String | yes | Host package for responses |

The plugin applies its current format to every request: `audio` -> `bestaudio/best`, `video` -> `best[ext=mp4]/best`.

### 2.2 `ACTION_CANCEL` = `com.musicvault.action.CANCEL`

Started with `Context.startService(intent)` (explicit, same service class).

| Extra | Type |
|---|---|
| `protocol_version` | int |
| `song_id` | String |
| `callback_package` | String |

Semantics: remove the job from the queue; if the work is already in progress, let the yt-dlp call finish, delete the produced files, and DO NOT notify outcomes for that `song_id` (the host has already reset to NONE).

## 3. Plugin -> host app responses

Explicit broadcasts with `setPackage(callback_package)`. The host receiver is an exported manifest receiver with an intent filter on the `RESULT_*` actions.

Each response includes: `protocol_version` (int), `request_id` (String), `song_id` (String).

### 3.1 `RESULT_STARTED` = `com.musicvault.action.RESULT_STARTED`

The plugin has started processing `song_id`. The host sets the state to `DOWNLOADING`.

### 3.2 `RESULT_PROGRESS` = `com.musicvault.action.RESULT_PROGRESS` (optional)

| Extra | Type |
|---|---|
| `progress` | int 0..100 |

The host does not persist progress (state remains DOWNLOADING): useful for logs/future UI.

### 3.3 `RESULT_COMPLETED` = `com.musicvault.action.RESULT_COMPLETED`

| Extra | Type | Mode |
|---|---|---|
| `result_title` | String | always |
| `result_artist` | String | always |
| `duration_seconds` | int | always (0 if unknown) |
| `file_path` | String | always (informational) |
| `file_name` | String | always (suggested/relative name) |
| `thumbnail_file_name` | String | always ("" if absent) |
| `file_uri` | String (content://) | handoff |
| `thumbnail_uri` | String (content://) | handoff |

- **direct**: `file_name` is the name of the file inside `target_dir` (contract: `%(title)s [%(id)s].%(ext)s`).
- **handoff**: `file_uri` is a FileProvider URI of the plugin with read permission granted via `grantUriPermission(callback_package, uri, FLAG_GRANT_READ_URI_PERMISSION)`; the host copies the file into its own vault folder (SAF if the configured folder is `content://`, otherwise file) and handles implicit revocation (reboot/revocation by the plugin).

### 3.4 `RESULT_FAILED` = `com.musicvault.action.RESULT_FAILED`

| Extra | Type |
|---|---|
| `error_message` | String |

The host sets the state to `FAILED`.

## 4. Host-side states (reference)

```text
NONE --enqueue--> QUEUED --RESULT_STARTED--> DOWNLOADING --+
  ^                                                         |
  |<-- cancel (ACTION_CANCEL + reset)                       v
  +<-- guard: responses for different states are ignored  COMPLETED | FAILED
```

## 5. Versioning

`PROTOCOL_VERSION = 1`, `MIN_PROTOCOL_VERSION = 1`. A plugin must respond to requests with a `protocol_version` it knows; the host ignores responses with a version lower than `MIN_PROTOCOL_VERSION`. Breaking changes => major version increment and update of this document in both repos.

---

# README.md

# MusicVault

Android app plugin for the MusicVault protocol (v1): it receives information to save in the vault from the host app and executes it using yt-dlp (Python runtime via Chaquopy), using the `MusicVault.py` script.

Why this app exists: the host app does not embed the Python/yt-dlp runtime (lighter APK, all ABIs supported, engine updatable independently from the player). Communication happens via the protocol described in `PROTOCOL.md`.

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
|  audio: bestaudio/best   video: best[ext=mp4]/best (progressive, no ffmpeg)
|  outtmpl '%(title)s [%(id)s].%(ext)s'
|  thumbnail .jpg alongside the file
v
App host  <--  explicit broadcasts RESULT_STARTED / RESULT_COMPLETED / RESULT_FAILED
```

File delivery modes:

- **direct**: the folder indicated by the host is accessible ("All files" permission granted to this app): yt-dlp writes directly there and the host receives the filenames;
- **handoff** (automatic fallback): folder is not writable -> yt-dlp writes to `data/com.musicvault.app/files/handoff/` (internal storage) and the file is delivered to the host as a `content://` URI (FileProvider + `grantUriPermission`); the host then imports it into its own vault folder.