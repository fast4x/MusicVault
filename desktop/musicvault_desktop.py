#!/usr/bin/env python3
"""MusicVault desktop plugin sidecar (protocol v1, NDJSON transport).

This is the desktop counterpart of the Android MusicVault plugin. It keeps
the same logical protocol (`enqueue` / `cancel`, `request_id`, events
`started` / `progress` / `completed` / `failed`) but replaces the Android
Service + BroadcastReceiver + FileProvider stack with a sidecar process
speaking line-delimited JSON on stdin/stdout.

Requests (one JSON object per line on stdin):
  {"op":"enqueue","protocol_version":1,"request_id":"...","song_id":"...",
   "url":"https://...","title":"...","artist":"...",
   "output_dir":"/abs/staging/<request_id>","target_dir":"...",
   "delivery":"handoff"}
  {"op":"cancel","song_id":"..."}          (or "request_id")
  {"op":"ping"}

Responses (one JSON object per line on stdout):
  {"event":"started","protocol_version":1,"request_id":"...","song_id":"..."}
  {"event":"progress","protocol_version":1,"request_id":"...","song_id":"...","progress":N}
  {"event":"completed","protocol_version":1,"request_id":"...","song_id":"...",
   "result_title":"...","result_artist":"...","duration_seconds":123,
   "file_path":"/abs/file","file_name":"...",
   "thumbnail_path":"/abs/thumb.jpg","thumbnail_file_name":"..."}
  {"event":"failed","protocol_version":1,"request_id":"...","song_id":"...",
   "error_message":"..."}

Everything that is not protocol JSON is written to stderr.
"""

from __future__ import annotations

import argparse
import contextlib
import importlib.util
import json
import os
import queue
import shutil
import subprocess
import sys
import threading
import uuid
from pathlib import Path

PROTOCOL_VERSION = 1
MIN_PROTOCOL_VERSION = 1

DEFAULT_FORMAT = "audio"
VALID_FORMATS = ("audio", "video")

_write_lock = threading.Lock()
_STDOUT = sys.stdout


def emit(payload: dict) -> None:
    """Write a single protocol event to stdout."""
    line = json.dumps(payload, ensure_ascii=False)
    with _write_lock:
        try:
            _STDOUT.write(line + "\n")
            _STDOUT.flush()
        except (BrokenPipeError, OSError):
            pass


def log(message: str) -> None:
    try:
        sys.stderr.write(f"[musicvault-desktop] {message}\n")
        sys.stderr.flush()
    except (BrokenPipeError, OSError):
        pass


def load_engine():
    """Load MusicVault.py from the plugin dir, repo layout or env override."""
    here = Path(__file__).resolve().parent
    candidates = []
    env_engine = os.environ.get("MUSICVAULT_ENGINE")
    if env_engine:
        candidates.append(Path(env_engine))
    candidates.extend([
        here / "MusicVault.py",
        here.parent / "app" / "src" / "main" / "python" / "MusicVault.py",
    ])
    for candidate in candidates:
        if candidate.is_file():
            spec = importlib.util.spec_from_file_location("musicvault_engine", candidate)
            if spec is None or spec.loader is None:
                continue
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            log(f"engine: {candidate}")
            return module
    raise FileNotFoundError(
        "MusicVault.py non trovato (copialo accanto a musicvault_desktop.py "
        "oppure imposta MUSICVAULT_ENGINE)"
    )


def load_config(config_path: Path | None) -> dict:
    data: dict = {}
    if config_path is not None and config_path.is_file():
        try:
            parsed = json.loads(config_path.read_text(encoding="utf-8"))
            if isinstance(parsed, dict):
                data = parsed
        except Exception as exc:  # noqa: BLE001
            log(f"config non leggibile ({config_path}): {exc}")
    return data


def resolve_format(cli_format: str | None, config: dict) -> str:
    raw = (
        cli_format
        or os.environ.get("MUSICVAULT_FORMAT")
        or config.get("format")
        or DEFAULT_FORMAT
    )
    value = str(raw).strip().lower()
    return value if value in VALID_FORMATS else DEFAULT_FORMAT


def remove_quiet(path: str | None) -> None:
    try:
        if path and os.path.isfile(path):
            os.remove(path)
    except OSError:
        pass


def merge_with_ffmpeg(result: dict) -> dict:
    """Merge separate video/audio tracks with ffmpeg (desktop replacement
    for Android MediaMuxer)."""
    video = result.get("merge_video")
    audio = result.get("merge_audio")
    final = result.get("path")
    if not video or not audio or not final:
        return result

    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        remove_quiet(video)
        remove_quiet(audio)
        remove_quiet(final)
        return {
            "error": (
                "ffmpeg non trovato: installalo nel PATH oppure usa il formato "
                "audio / un video MP4 progressivo"
            )
        }

    cmd = [
        ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
        "-i", video, "-i", audio,
        "-c", "copy", "-movflags", "+faststart",
        final,
    ]
    try:
        completed = subprocess.run(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            timeout=600,
        )
    except Exception as exc:  # noqa: BLE001
        remove_quiet(video)
        remove_quiet(audio)
        remove_quiet(final)
        return {"error": f"ffmpeg fallito: {exc}"}
    finally:
        remove_quiet(video)
        remove_quiet(audio)

    if completed.returncode != 0 or not os.path.isfile(final) or os.path.getsize(final) == 0:
        remove_quiet(final)
        detail = (completed.stderr or "").strip().splitlines()
        detail_text = detail[-1] if detail else f"exit code {completed.returncode}"
        return {"error": f"ffmpeg merge fallito: {detail_text}"}

    merged = dict(result)
    merged.pop("merge_video", None)
    merged.pop("merge_audio", None)
    return merged


class Job:
    def __init__(self, request: dict, output_dir: str):
        self.request = request
        self.request_id = str(request.get("request_id") or "")
        self.song_id = str(request.get("song_id") or "")
        self.url = str(request.get("url") or "")
        self.title = str(request.get("title") or "")
        self.artist = str(request.get("artist") or "")
        self.output_dir = output_dir
        self.cancelled = False
        self.started = False


class PluginWorker:
    def __init__(self, engine, output_format: str, default_root: Path):
        self.engine = engine
        self.format = output_format
        self.default_root = default_root
        self.queue: "queue.Queue[Job]" = queue.Queue()
        self.lock = threading.Lock()
        self.jobs: dict[str, Job] = {}
        self.thread = threading.Thread(target=self._loop, name="musicvault-worker", daemon=True)
        self.thread.start()

    def _default_output_dir(self, request_id: str) -> str:
        safe = "".join(c for c in request_id if c.isalnum() or c in "-_") or uuid.uuid4().hex
        path = self.default_root / safe
        path.mkdir(parents=True, exist_ok=True)
        return str(path)

    def submit(self, request: dict) -> None:
        protocol_version = request.get("protocol_version", 0)
        request_id = str(request.get("request_id") or "")
        song_id = str(request.get("song_id") or "")

        try:
            protocol_version = int(protocol_version)
        except (TypeError, ValueError):
            protocol_version = 0

        def fail(message: str) -> None:
            emit({
                "event": "failed",
                "protocol_version": PROTOCOL_VERSION,
                "request_id": request_id,
                "song_id": song_id,
                "error_message": message,
            })

        if protocol_version < MIN_PROTOCOL_VERSION:
            fail(f"protocollo non supportato: v{protocol_version}")
            return
        if not request_id or not song_id:
            fail("request_id e song_id sono obbligatori")
            return
        url = str(request.get("url") or "").strip()
        if not url.lower().startswith("https://"):
            fail("url non valido: e' richiesto https")
            return

        output_dir = str(request.get("output_dir") or "").strip()
        if not output_dir:
            output_dir = self._default_output_dir(request_id)
        try:
            os.makedirs(output_dir, exist_ok=True)
        except OSError as exc:
            fail(f"cartella di output non creabile: {exc}")
            return

        job = Job(request, output_dir)
        with self.lock:
            self.jobs[request_id] = job
        self.queue.put(job)

    def cancel(self, song_id: str = "", request_id: str = "") -> None:
        with self.lock:
            targets = []
            for job in self.jobs.values():
                if request_id and job.request_id == request_id:
                    targets.append(job)
                elif song_id and job.song_id == song_id:
                    targets.append(job)
            for job in targets:
                job.cancelled = True
                if not job.started:
                    self.jobs.pop(job.request_id, None)

        if song_id or request_id:
            log(f"cancel song_id='{song_id}' request_id='{request_id}' ({len(targets)} job)")

    def _loop(self) -> None:
        while True:
            job = self.queue.get()
            try:
                self._run_job(job)
            except Exception as exc:  # noqa: BLE001
                log(f"errore imprevisto job {job.request_id}: {exc}")
                self._fail(job, str(exc))
            finally:
                self.queue.task_done()

    def _fail(self, job: Job, message: str) -> None:
        with self.lock:
            if job.cancelled:
                self.jobs.pop(job.request_id, None)
                return
        emit({
            "event": "failed",
            "protocol_version": PROTOCOL_VERSION,
            "request_id": job.request_id,
            "song_id": job.song_id,
            "error_message": message,
        })
        with self.lock:
            self.jobs.pop(job.request_id, None)

    def _run_job(self, job: Job) -> None:
        with self.lock:
            if job.cancelled:
                self.jobs.pop(job.request_id, None)
                return
            job.started = True

        emit({
            "event": "started",
            "protocol_version": PROTOCOL_VERSION,
            "request_id": job.request_id,
            "song_id": job.song_id,
        })

        try:
            os.makedirs(job.output_dir, exist_ok=True)
        except OSError as exc:
            self._fail(job, f"cartella di output non creabile: {exc}")
            return

        # MusicVault.py may print diagnostic text: keep stdout clean.
        try:
            with contextlib.redirect_stdout(sys.stderr):
                result = self.engine.download(job.url, job.output_dir, mode=self.format)
                if "error" not in result and (result.get("merge_video") or result.get("merge_audio")):
                    result = merge_with_ffmpeg(result)
        except Exception as exc:  # noqa: BLE001
            result = {"error": str(exc)}

        if job.cancelled:
            shutil.rmtree(job.output_dir, ignore_errors=True)
            with self.lock:
                self.jobs.pop(job.request_id, None)
            return

        if "error" in result:
            shutil.rmtree(job.output_dir, ignore_errors=True)
            self._fail(job, str(result.get("error") or "Download non riuscito"))
            return

        file_path = result.get("path") or ""
        file_name = result.get("filename") or (os.path.basename(file_path) if file_path else "")
        if not file_path or not os.path.isfile(file_path):
            shutil.rmtree(job.output_dir, ignore_errors=True)
            self._fail(job, "File scaricato non trovato nella cartella di lavoro")
            return

        thumbnail_name = result.get("thumbnail_filename") or ""
        thumbnail_path = os.path.join(job.output_dir, thumbnail_name) if thumbnail_name else ""
        if thumbnail_path and not os.path.isfile(thumbnail_path):
            thumbnail_path = ""
            thumbnail_name = ""

        duration_raw = result.get("duration") or 0
        try:
            duration = int(round(float(duration_raw)))
        except (TypeError, ValueError):
            duration = 0

        emit({
            "event": "progress",
            "protocol_version": PROTOCOL_VERSION,
            "request_id": job.request_id,
            "song_id": job.song_id,
            "progress": 100,
        })
        emit({
            "event": "completed",
            "protocol_version": PROTOCOL_VERSION,
            "request_id": job.request_id,
            "song_id": job.song_id,
            "result_title": result.get("title") or job.title or job.song_id,
            "result_artist": result.get("artist") or job.artist or "",
            "duration_seconds": duration,
            "file_path": file_path,
            "file_name": file_name,
            "thumbnail_path": thumbnail_path,
            "thumbnail_file_name": thumbnail_name,
        })
        with self.lock:
            self.jobs.pop(job.request_id, None)


def main() -> int:
    parser = argparse.ArgumentParser(description="MusicVault desktop plugin sidecar")
    parser.add_argument("--config", default=None, help="path to config.json")
    parser.add_argument("--format", default=None, choices=VALID_FORMATS, help="override output format")
    args = parser.parse_args()

    script_dir = Path(__file__).resolve().parent
    config_path = Path(args.config) if args.config else (script_dir / "config.json")
    config = load_config(config_path)
    output_format = resolve_format(args.format, config)
    log(f"avvio: formato={output_format} config={config_path}")

    try:
        engine = load_engine()
    except Exception as exc:  # noqa: BLE001
        log(f"ERRORE motore: {exc}")
        return 2

    default_root = script_dir / ".handoff"
    worker = PluginWorker(engine, output_format, default_root)
    log("pronto (NDJSON su stdin/stdout)")

    try:
        for raw_line in sys.stdin:
            line = raw_line.strip()
            if not line:
                continue
            try:
                request = json.loads(line)
            except json.JSONDecodeError as exc:
                log(f"JSON non valido: {exc}")
                continue
            if not isinstance(request, dict):
                continue
            op = str(request.get("op") or "enqueue").lower()
            if op == "enqueue":
                worker.submit(request)
            elif op == "cancel":
                worker.cancel(
                    song_id=str(request.get("song_id") or ""),
                    request_id=str(request.get("request_id") or ""),
                )
            elif op == "ping":
                emit({"event": "pong", "protocol_version": PROTOCOL_VERSION})
            elif op == "shutdown":
                break
            else:
                log(f"op sconosciuta: {op}")
    except KeyboardInterrupt:
        pass
    finally:
        log("uscita")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
