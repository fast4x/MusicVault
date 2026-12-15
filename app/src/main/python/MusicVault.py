# MusicVault.py - motore yt-dlp dell'app plugin MusicVault
#
# Parametro mode: 'audio' | 'video'. La logica yt-dlp resta quella storica
# (outtmpl, header/UA, player_client, thumbnail).

import yt_dlp
import os
import urllib.request

USER_AGENT = 'Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36'


def _resolve_media_filename(ydl, info, output_dir):
    """Nome del file audio/video effettivamente prodotto da yt-dlp.

    Usa i percorsi restituiti da yt-dlp (requested_downloads / prepare_filename)
    e verifica che il file esista davvero nella cartella di lavoro. Solo come
    ultima risorsa sceglie il file regolare piu' recente, escludendo thumbnail e
    file temporanei (.part/.ytdl): la cartella handoff e' persistente, quindi
    scandirla con un confronto parziale del titolo poteva selezionare la
    thumbnail o un file residuo di un job precedente.
    """
    candidates = []

    downloads = info.get('requested_downloads') or []
    for entry in downloads:
        if isinstance(entry, dict):
            for key in ('filepath', 'filename', '_filename'):
                value = entry.get(key)
                if value:
                    candidates.append(value)

    for key in ('filepath', 'filename', '_filename'):
        value = info.get(key)
        if value:
            candidates.append(value)

    try:
        prepared = ydl.prepare_filename(info)
        if prepared:
            candidates.append(prepared)
    except Exception:
        pass

    for path in candidates:
        name = os.path.basename(path)
        if name and os.path.isfile(os.path.join(output_dir, name)):
            return name

    newest = None
    newest_mtime = -1.0
    try:
        for name in os.listdir(output_dir):
            lower = name.lower()
            if lower.endswith(('.part', '.ytdl', '.jpg', '.jpeg', '.png', '.webp')):
                continue
            path = os.path.join(output_dir, name)
            if not os.path.isfile(path):
                continue
            mtime = os.path.getmtime(path)
            if mtime > newest_mtime:
                newest, newest_mtime = name, mtime
    except OSError:
        return None
    return newest


# Senza ffmpeg (yt-dlp in-process) e senza JavaScript runtime (necessario a
# yt-dlp 2026 per alcuni client YouTube) il download usa i client di default
# scelti da yt-dlp (visionos, che non richiede JS). I formati disponibili sono
# quindi stream separati:
#  - audio: 'bestaudio/best' (scarica subito la traccia audio);
#  - video: si cerca prima un progressivo MP4 con audio+video; se assente,
#    si scaricano video (MP4/H.264) e audio (M4A/AAC) separati e Kotlin li
#    unisce con MediaMuxer (nessun ffmpeg).
# I selettori con [vcodec!=none][acodec!=none] escludono stream separati e
# storyboard.
FORMAT_AUDIO = 'bestaudio/best'
FORMAT_VIDEO = (
    'best[ext=mp4][vcodec!=none][acodec!=none]/'
    'best[vcodec!=none][acodec!=none]/'
    'best[ext=mp4]/best'
)
FORMAT_VIDEO_PART = 'bestvideo[ext=mp4][vcodec^=avc1]'
FORMAT_AUDIO_PART = 'bestaudio[ext=m4a]'

# Tentativi in ordine: prima i client di default di yt-dlp (yt-dlp mantiene la
# propria rotazione), poi alcuni client espliciti come ripiego. NON si forza
# ['android', 'web'] come unico client: su alcuni video restituisce solo
# storyboard/nessun formato media ("Requested format is not available").
DOWNLOAD_ATTEMPTS = (
    {},
    {'extractor_args': {'youtube': {'player_client': ['android_vr']}}},
    {'extractor_args': {'youtube': {'player_client': ['ios']}}},
    {'extractor_args': {'youtube': {'player_client': ['tv']}}},
)

# Errori per cui ha senso ritentare con un altro client YouTube.
_RETRYABLE_ERROR_HINTS = (
    'requested format is not available',
    '403',
    'no video formats found',
    'player',
)

# Base comune delle opzioni yt-dlp. NIENTE http_headers/User-Agent fisso:
# yt-dlp imposta gli header coerenti con il client scelto.
_BASE_YDL_OPTS = {
    'quiet': True,
    'no_warnings': True,
}


def _download_thumbnail(url, output_dir, base_name):
    """Scarica la thumbnail come <base_name>.jpg. Ritorna il nome o ''."""
    if not url:
        return ''
    thumbnail_filename = base_name + '.jpg'
    thumbnail_path = os.path.join(output_dir, thumbnail_filename)
    try:
        # L'User-Agent serve solo qui (urllib non usa quelli di yt-dlp)
        req = urllib.request.Request(url, headers={'User-Agent': USER_AGENT})
        with urllib.request.urlopen(req) as response, open(thumbnail_path, 'wb') as out_file:
            out_file.write(response.read())
        return thumbnail_filename
    except Exception as thumb_e:
        # Se la thumbnail fallisce, non blocchiamo tutto il download!
        print(f"Errore thumbnail: {thumb_e}")
        try:
            if os.path.exists(thumbnail_path):
                os.remove(thumbnail_path)
        except OSError:
            pass
        return ''


def _attempt_download(url, output_dir, extra_opts):
    """Un singolo tentativo di download. Ritorna il dict di esito o {'error'}."""
    ydl_opts = dict(_BASE_YDL_OPTS)
    ydl_opts['outtmpl'] = os.path.join(output_dir, '%(title)s [%(id)s].%(ext)s')
    ydl_opts.update(extra_opts)

    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url, download=True)

            title = info.get('title', '') or ''

            actual_file = _resolve_media_filename(ydl, info, output_dir)
            if not actual_file:
                return {
                    'error': 'File scaricato non trovato nella cartella di lavoro'
                }

            thumbnail_filename = _download_thumbnail(
                info.get('thumbnail', ''), output_dir,
                os.path.splitext(actual_file)[0],
            )

            return {
                'path': os.path.join(output_dir, actual_file),
                'filename': actual_file,
                'thumbnail_filename': thumbnail_filename,
                'title': title,
                'duration': info.get('duration', 0),
                'artist': info.get('uploader', ''),
            }

    except Exception as e:
        # Cattura qualsiasi errore di yt-dlp e ritornalo a Kotlin invece di far crashare tutto
        return {
            'error': str(e)
        }


def _remove_quiet(path):
    try:
        if path and os.path.isfile(path):
            os.remove(path)
    except OSError:
        pass


def _download_part(url, output_dir, fmt, part_suffix):
    """Scarica una singola traccia (video o audio) con nome temporaneo."""
    opts = dict(_BASE_YDL_OPTS)
    opts['format'] = fmt
    opts['outtmpl'] = os.path.join(output_dir, '%(title)s [%(id)s].' + part_suffix + '.%(ext)s')
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=True)
        filename = _resolve_media_filename(ydl, info, output_dir)
    return info, filename


def _attempt_split_video(url, output_dir):
    """Video senza formato muxed: scarica video (MP4/H.264) e audio (M4A/AAC)
    separati e restituisce i due percorsi temporanei in merge_video/merge_audio.
    L'unione in un unico MP4 avviene lato Kotlin con MediaMuxer (no ffmpeg)."""
    video_file = None
    try:
        vinfo, video_file = _download_part(url, output_dir, FORMAT_VIDEO_PART, 'video')
        if not video_file:
            return {'error': 'Traccia video non trovata dopo il download'}
        try:
            _, audio_file = _download_part(url, output_dir, FORMAT_AUDIO_PART, 'audio')
        except Exception as audio_e:
            _remove_quiet(os.path.join(output_dir, video_file))
            return {'error': str(audio_e)}
        if not audio_file:
            _remove_quiet(os.path.join(output_dir, video_file))
            return {'error': 'Traccia audio non trovata dopo il download'}

        video_stem, video_ext = os.path.splitext(video_file)
        suffix = '.video'
        base = video_stem[:-len(suffix)] if video_stem.endswith(suffix) else video_stem
        final_file = base + (video_ext or '.mp4')

        thumbnail_filename = _download_thumbnail(
            vinfo.get('thumbnail', ''), output_dir, base,
        )

        return {
            'path': os.path.join(output_dir, final_file),
            'filename': final_file,
            'thumbnail_filename': thumbnail_filename,
            'title': vinfo.get('title', '') or '',
            'duration': vinfo.get('duration', 0) or 0,
            'artist': vinfo.get('uploader', '') or '',
            'merge_video': os.path.join(output_dir, video_file),
            'merge_audio': os.path.join(output_dir, audio_file),
        }
    except Exception as e:
        return {'error': str(e)}


def _try_attempts(url, output_dir, chosen_format):
    first_error = None
    last_error = 'Download non riuscito'
    for extra in DOWNLOAD_ATTEMPTS:
        opts = dict(extra)
        opts['format'] = chosen_format
        result = _attempt_download(url, output_dir, opts)
        if 'error' not in result:
            return result
        if first_error is None:
            first_error = result['error']
        last_error = result['error']
        lower = str(last_error).lower()
        if not any(hint in lower for hint in _RETRYABLE_ERROR_HINTS):
            # Errore non legato a formato/client (video non disponibile, DRM,
            # rete, ...): inutile ritentare con altri client.
            break
    return {'error': first_error or last_error}


def download(url, output_dir, mode='audio'):
    if mode == 'video':
        result = _try_attempts(url, output_dir, FORMAT_VIDEO)
        if 'error' not in result:
            return result
        # Nessun MP4 progressivo (audio+video) disponibile: prova le tracce
        # separate; verranno unite da MediaMuxer lato Kotlin.
        split = _attempt_split_video(url, output_dir)
        if 'error' not in split:
            return split
        lower = str(result['error']).lower()
        if 'requested format is not available' in lower:
            return {'error': split['error']}
        return result
    return _try_attempts(url, output_dir, FORMAT_AUDIO)


def get_info(url):
    """
    Recupera solo i metadati senza scaricare.
    """
    ydl_opts = {
        'quiet': True,
        'no_warnings': True,
        'http_headers': {
            'User-Agent': USER_AGENT,
        },
    }
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url, download=False)
            path = ydl.prepare_filename(info)
            return {
                'path': path,
                'filename': os.path.basename(path),
                'title': info.get('title', ''),
                'duration': info.get('duration', 0),
                'thumbnail': info.get('thumbnail', ''),
                'artist': info.get('uploader', ''),
            }
    except Exception as e:
        return {
            'error': str(e)
        }
