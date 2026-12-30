"""YouTube search + stream resolution + downloads, bundled with yt-dlp via Chaquopy.

Every entry point takes and returns a JSON string so the Kotlin side never has to
navigate Chaquopy's dynamic object graph. Failures are returned as ``{"error": "..."}``
instead of raising, because an exception crossing the bridge loses the useful part of
yt-dlp's message.

Traffic strategies:
  * Search always uses one stable desktop User-Agent - the search page parses embedded
    player config that rejects rotated/odd UAs, which is how "no results" usually creeps in.
  * Stream/download extraction never forces a YouTube ``player_client`` up front: the
    default set yt-dlp tunes for this JS-less environment is tried first, then a ladder of
    explicit clients. Forcing a client that now needs a PO Token is what causes the classic
    "Requested format is not available" (or a silent no-playback) on newer yt-dlp builds.
"""

import json
import os
import time

# Search keeps one well-known desktop Chrome UA. Rotating it makes YouTube's search page
# return an empty result list far more often than rotating it helps.
SEARCH_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/122.0.0.0 Safari/537.36"
)

# Downloaded bytes are reported through a dict instead of yt-dlp's stdout so a second
# Kotlin thread can poll a single number instead of scraping logcat.
_PROGRESS = {}

_OPTS = {
    "quiet": True,
    "no_warnings": True,
    "noplaylist": True,
    "cachedir": False,
    "socket_timeout": 12,
    "retries": 1,
    "extractor_retries": 2,
    "sleep_interval_requests": 0.5,
    "geo_bypass": True,
    "format": "bestaudio/best",
}

# Player clients are tried in order until one yields a URL that actually serves bytes.
# yt-dlp's "success" only means it parsed a URL - clients that now need a PO Token (or that
# YouTube has since changed) hand back links that answer 403, which is why the ladder alone
# is not enough: _probe() validates every candidate and the loop keeps walking. These names
# are validated by yt-dlp itself, so an unknown one merely wastes a single attempt.
_CLIENTS = [
    "default",
    "visionos",
    "tv_samsung",
    "web_embedded",
    "mweb",
    "android",
    "ios",
    "tv",
    "tv_simply",
    "web_safari",
    "web",
]

# Stream URLs stay valid for a while; cache them so replaying a song is instant instead
# of another slow round trip to the extractor.
_RESOLVE_CACHE = {}
_RESOLVE_TTL = 900  # 15 minutes

# Autocomplete answers for typed prefixes barely change, so keep them around briefly to make
# backspacing and re-typing instant instead of another round trip.
_SUGGEST_CACHE = {}
_SUGGEST_TTL = 600  # 10 minutes

# Fetching the same pasted link twice should feel instant, so keep preview metadata briefly.
_FETCH_CACHE = {}
_FETCH_TTL = 600  # 10 minutes


def _cap_format(height):
    """The most specific height-capped muxed format selector for the given resolution.
    Prefers mp4 (Android decodes it everywhere), then any muxed stream."""
    base = "best[height<=%d]" % max(240, int(height))
    if height >= 2160:
        base = "best[height<=2160]"
    return "%s[ext=mp4]/%s/best" % (base, base)


def _device_opts(base_format=None):
    """Options shared by stream + download extraction.

    No User-Agent is forced here: yt-dlp picks the right UA per player client, and the
    extractor returns the exact ``http_headers`` it signed the URL with, which the player
    replays verbatim. Forcing our own UA is what makes the CDN answer the later media
    request with 403."""
    opts = dict(_OPTS)
    if base_format:
        opts["format"] = base_format
    return opts


def _apply_client(opts, client):
    """Clone [opts] configured to extract with a single YouTube player client."""
    attempt = dict(opts)
    if client and client != "default":
        attempt["extractor_args"] = {"youtube": {"player_client": [client]}}
    return attempt


def _run(func):
    try:
        return json.dumps(func())
    except Exception as exc:  # noqa: BLE001 - bridge wants the message, not a traceback
        return json.dumps({"error": str(exc) or type(exc).__name__})


_CLIENT_BY_CODE = {
    "ANDROID": "android",
    "ANDROID_VR": "android_vr",
    "IOS": "ios",
    "TVHTML5": "tv",
    "TVHTML5_SAMSUNG": "tv_samsung",
    "TVHTML5_SIMPLY_EMBEDDED_PLAYER": "tv_simply",
    "MWEB": "mweb",
    "WEB": "web",
    "WEB_SAFARI": "web_safari",
    "WEB_EMBEDDED_PLAYER": "web_embedded",
    "VISIONOS": "visionos",
}


def _probe(url, headers=None):
    """Confirm a resolved URL serves bytes the exact way Media3 will ask for them.

    Media3's DefaultHttpDataSource opens with NO Range header (position=0, length unset)
    and sends Accept-Encoding: gzip, replaying only the yt-dlp headers StreamHeaders keeps.
    The old bytes=0-1 probe let android_vr's itag 18 URLs through: they answer 206 to a
    bounded Range but 403 to Media3's open-ended request, so playback died immediately with
    a 403 even though extraction "succeeded". Probing without Range rejects those URLs and
    makes the ladder keep walking to a client that actually plays."""
    if not url or not str(url).startswith(("http://", "https://")):
        return False
    import urllib.request

    safe = {
        str(k): str(v)
        for k, v in (headers or {}).items()
        if str(k).lower() not in ("accept-encoding", "range", "connection")
    }
    safe["Accept-Encoding"] = "identity"
    request = urllib.request.Request(str(url), headers=safe, method="GET")
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            ctype = (response.headers.get("Content-Type") or "").lower()
            return 200 <= int(response.status) < 300 and "text/html" not in ctype and len(response.read(16)) > 0
    except Exception:  # noqa: BLE001 - any failure means "this candidate is dead"
        return False


def _payload_playable(payload):
    """True when every URL a payload would hand to Media3 actually serves bytes."""
    if not payload:
        return False
    video = payload.get("video_url")
    if not video or not _probe(video, payload.get("video_headers")):
        return False
    audio = payload.get("audio_url")
    if audio and not _probe(audio, payload.get("audio_headers")):
        return False
    return True


def _pick_audio(info):
    """Best playable (url, headers) from an extracted info dict. Prefers the requested
    format that actually carries audio; falls back to the single muxed file."""
    formats = info.get("requested_formats") or []
    pick = next((f for f in formats if f.get("acodec") not in (None, "none")), None)
    if pick is None:
        pick = info
    url = pick.get("url") or info.get("url")
    if not url:
        return None, {}
    headers = pick.get("http_headers") or info.get("http_headers") or {}
    return url, headers


def _pick_streams(info):
    """Split an extraction into (video, audio) format dicts. For a site that muxes audio
    and video into one file, only [video] is returned and [audio] is None."""
    formats = info.get("requested_formats") or []
    video = next((f for f in formats if f.get("vcodec") not in (None, "none")), None)
    audio = next((f for f in formats if f.get("acodec") not in (None, "none")), None)
    if video is None and audio is None and info.get("url"):
        return info, None
    return video, audio


def _dash_payload(info):
    """Shape an extraction into the video_url/video_headers[/audio_url] payload Media3
    merges on the fly. Falls back to a single (possibly muxed) file when a site has no
    separate audio track, which is the norm for Instagram."""
    if info is None:
        return {}
    video, audio = _pick_streams(info)
    if video is not None and audio is not None:
        return {
            "video_url": video.get("url"),
            "video_headers": {str(k): str(v) for k, v in (video.get("http_headers") or {}).items()},
            "audio_url": audio.get("url"),
            "audio_headers": {str(k): str(v) for k, v in (audio.get("http_headers") or {}).items()},
            "id": info.get("id"),
            "title": info.get("title") or "",
            "channel": info.get("channel") or info.get("uploader") or "",
            "duration": info.get("duration"),
            "thumbnail": info.get("thumbnail") or "",
        }
    # One single file (or only one of the two). Play it as-is.
    url, headers = _pick_audio(info)
    if not url:
        return {}
    return {
        "video_url": url,
        "video_headers": {str(k): str(v) for k, v in (headers or {}).items()},
        "title": info.get("title") or "",
        "thumbnail": info.get("thumbnail") or "",
        "merged": False,
    }


def _has_video(fmt):
    return fmt.get("vcodec") not in (None, "none")


def _has_audio(fmt):
    return fmt.get("acodec") not in (None, "none")


def _headers(fmt):
    return {str(k): str(v) for k, v in (fmt.get("http_headers") or {}).items()}


def _best_by_height(items):
    if not items:
        return None
    return max(
        items,
        key=lambda f: (
            f.get("height") or 0,
            f.get("tbr") or f.get("vbr") or 0,
            1 if f.get("ext") == "mp4" else 0,
        ),
    )


def _best_audio(items):
    if not items:
        return None
    return max(
        items,
        key=lambda f: (1 if f.get("ext") == "m4a" else 0, f.get("abr") or f.get("tbr") or 0),
    )


def _headers_of(fmt):
    return {str(k): str(v) for k, v in (fmt.get("http_headers") or {}).items()}


def _single_payload(fmt, info):
    if not fmt or not fmt.get("url"):
        return {}
    return {
        "video_url": fmt.get("url"),
        "video_headers": _headers_of(fmt),
        "id": info.get("id"),
        "title": info.get("title") or "",
        "channel": info.get("channel") or info.get("uploader") or "",
        "duration": info.get("duration"),
        "thumbnail": info.get("thumbnail") or "",
        "merged": fmt.get("acodec") not in (None, "none"),
    }


def _playback_payload(info, max_height=1080):
    """A playable payload built from the raw format list, not yt-dlp's pick.

    YouTube serves 1080p and above only as a video-only track, so the best video track is
    paired with the best audio track for Media3 to merge (MergingMediaSource). Instagram
    serves one progressive file with both tracks, returned as a single source. Choosing
    from the format list ourselves keeps video and audio from ever getting separated."""
    if not info:
        return {}
    formats = [f for f in (info.get("formats") or []) if f.get("url")]
    if not formats and info.get("url"):
        formats = [info]
    if not formats:
        return {}

    cap = int(max_height) if max_height else 0
    video_only = [f for f in formats if f.get("vcodec") not in (None, "none") and f.get("acodec") in (None, "none")]
    progressive = [f for f in formats if f.get("vcodec") not in (None, "none") and f.get("acodec") not in (None, "none")]
    audio_only = [f for f in formats if f.get("acodec") not in (None, "none") and f.get("vcodec") in (None, "none")]

    def within(items):
        if max_height is None or int(max_height) <= 0:
            return items
        capped = [f for f in items if (f.get("height") or 0) <= int(max_height)]
        return capped or items

    best_video_only = _best_by_height(within(video_only))
    best_progressive = _best_by_height(within(progressive))

    best = best_video_only
    if best_progressive is not None and (
        best is None or (best_progressive.get("height") or 0) >= (best.get("height") or 0)
    ):
        best = best_progressive

    if best is None:
        best_audio = _best_audio(within(audio_only))
        return _single_payload(best_audio, info) if best_audio else {}

    if best.get("acodec") not in (None, "none"):
        return _single_payload(best, info)

    best_audio = _best_audio(audio_only) or _best_audio(progressive)
    if best_audio is None:
        return _single_payload(best, info)
    return {
        "video_url": best.get("url"),
        "video_headers": _headers_of(best),
        "audio_url": best_audio.get("url"),
        "audio_headers": _headers_of(best_audio),
        "id": info.get("id"),
        "title": info.get("title") or "",
        "channel": info.get("channel") or info.get("uploader") or "",
        "duration": info.get("duration"),
        "thumbnail": info.get("thumbnail") or "",
    }


def search(query, limit=25):
    """Flat search. A throttled endpoint answers with an empty playlist, so retry and,
    as a last resort, re-run without extract_flat (full extraction is heavier but often
    still passes through)."""

    def job():
        import yt_dlp

        url = "ytsearch%d:%s" % (int(limit), str(query))
        results = []
        last_flat = None
        for attempt in range(2):
            opts = dict(
                dict(_OPTS, extract_flat=True),
                http_headers={"User-Agent": SEARCH_UA},
            )
            try:
                with yt_dlp.YoutubeDL(opts) as ydl:
                    info = ydl.extract_info(url, download=False)
                entries = [e for e in (info.get("entries") or []) if e]
                if entries:
                    results = entries
                    break
            except Exception as exc:  # noqa: BLE001
                last_flat = exc
            time.sleep(1.2 * (attempt + 1))

        if not results:
            # Last resort: full extraction. Slower, but it refuses to give up quietly.
            try:
                opts = dict(
                    dict(_OPTS, extract_flat=False),
                    http_headers={"User-Agent": SEARCH_UA},
                )
                with yt_dlp.YoutubeDL(opts) as ydl:
                    info = ydl.extract_info(url, download=False)
                results = [e for e in (info.get("entries") or []) if e]
            except Exception as exc:  # noqa: BLE001
                last_flat = exc

        out = []
        for entry in results:
            if not entry:
                continue
            out.append(
                {
                    "id": entry.get("id"),
                    "title": entry.get("title") or "",
                    "channel": entry.get("channel") or entry.get("uploader") or "",
                    "duration": entry.get("duration"),
                    "thumbnail": entry.get("thumbnail")
                    or "https://i.ytimg.com/vi/%s/hqdefault.jpg" % entry.get("id", ""),
                    "views": entry.get("view_count"),
                }
            )
        if not out:
            return {"results": [], "note": "YouTube rate-limited this network" if last_flat is not None else ""}
        return {"results": out}

    return _run(job)


def suggest(query, limit=10):
    """YouTube's own search autocomplete (the dropdown suggestions), via the public
    complete/search endpoint. Cheap and fast compared to a full search.

    The endpoint only answers for certain ``client`` values: ``firefox`` now returns
    HTTP 400, and ``youtube`` wraps its JSON in ``window.google.ac.h(...)`` with each
    entry shaped like ``[text, score, ...]``. Several clients are tried so a single
    one being blocked upstream never means "no suggestions"."""

    def parse(raw):
        text = raw.strip()
        # Strip a JSONP callback wrapper like window.google.ac.h( ... ).
        if "(" in text and text.endswith(")"):
            text = text[text.find("(") + 1:text.rfind(")")]
        data = json.loads(text)
        items = data[1] if isinstance(data, list) and len(data) > 1 else []
        out = []
        for x in items:
            if isinstance(x, str):
                out.append(x)
            elif isinstance(x, list) and x and isinstance(x[0], str):
                out.append(x[0])
        return out

    def job():
        import urllib.parse
        import urllib.request

        q = str(query or "").strip()
        if not q:
            return {"suggestions": []}

        # Every prefix the user types is requested as they type, so a tiny TTL cache turns
        # backspacing and repeated prefixes into an instant response.
        key = "%s\n%s" % (q.lower(), int(limit))
        hit = _SUGGEST_CACHE.get(key)
        if hit and (time.time() - hit[0]) < _SUGGEST_TTL:
            return {"suggestions": hit[1]}

        quoted = urllib.parse.quote(q)
        for client in ("youtube", "youtube-reduced", "firefox"):
            url = (
                "https://suggestqueries-clients6.youtube.com/complete/search"
                "?ds=yt&hl=en&client=%s&q=%s" % (client, quoted)
            )
            try:
                req = urllib.request.Request(url, headers={"User-Agent": SEARCH_UA})
                with urllib.request.urlopen(req, timeout=4) as resp:
                    out = parse(resp.read().decode("utf-8", "replace"))
                if out:
                    items = [str(x) for x in out][: int(limit)]
                    _SUGGEST_CACHE[key] = (time.time(), items)
                    return {"suggestions": items}
            except Exception:  # noqa: BLE001 - try the next client
                continue
        return {"suggestions": []}

    return _run(job)


def _stream(target, base_format, clients=None):
    """Pull a playable stream URL + headers. Falls back through more permissive format
    selectors AND the whole player-client ladder, so a single client's "Requested format
    is not available" never kills playback."""
    ladder = list(clients or _CLIENTS)

    def job():
        import yt_dlp

        def attempt(opts, target_url):
            with yt_dlp.YoutubeDL(opts) as ydl:
                return ydl.extract_info(target_url, download=False)

        target_url = str(target)
        if not target_url.startswith(("http://", "https://")):
            target_url = "https://www.youtube.com/watch?v=%s" % target_url

        info = None
        url = None
        headers = {}
        last_error = None
        for fmt in (base_format, "best", "18"):
            for client in ladder:
                opts = dict(_device_opts(fmt), extract_flat=False)
                try:
                    candidate = attempt(_apply_client(opts, client), target_url)
                except Exception as exc:  # noqa: BLE001 - try the next client/format
                    last_error = exc
                    continue
                found_url, found_headers = _pick_audio(candidate)
                if found_url and _probe(found_url, found_headers):
                    info, url, headers = candidate, found_url, found_headers
                    break
            if url:
                break

        if not url:
            raise RuntimeError("No playable stream (%s)" % (last_error or "unknown"))

        return {
            "url": url,
            "headers": {str(k): str(v) for k, v in (headers or {}).items()},
            "id": info.get("id"),
            "title": info.get("title") or "",
            "channel": info.get("channel") or info.get("uploader") or "",
            "duration": info.get("duration"),
            "thumbnail": info.get("thumbnail") or "",
        }

    return _run(job)


def resolve(video_id, max_height=720, video_url=None):
    """Return a playable muxed (audio+video) stream up to [max_height], plus the headers
    Media3 needs to fetch it. Music gets its audio from the muxed stream, and the in-app
    player can attach a surface to the same stream to render the video when it has one.
    Answers from the short-lived cache make replays instant."""
    key = "v:%d:%s" % (int(max_height), str(video_id))
    hit = _RESOLVE_CACHE.get(key)
    if hit is not None and time.time() - hit[0] < _RESOLVE_TTL:
        return json.dumps(hit[1])

    target = video_url or "https://www.youtube.com/watch?v=%s" % video_id
    payload = json.loads(_stream(target, _cap_format(int(max_height))))
    if payload.get("url"):
        _RESOLVE_CACHE[key] = [time.time(), payload]
        if len(_RESOLVE_CACHE) > 32:
            _RESOLVE_CACHE.pop(next(iter(_RESOLVE_CACHE)))
    return json.dumps(payload)


def resolve_retry(video_id, max_height=720, failed_client=""):
    """Bypass the short-lived cache and rotate past the client whose URL just failed, so an
    auto-fix never hands back the same dead signed URL with the same User-Agent."""
    key = "v:%d:%s" % (int(max_height), str(video_id))
    _RESOLVE_CACHE.pop(key, None)
    ladder = list(_CLIENTS)
    failed = _CLIENT_BY_CODE.get(str(failed_client or "").upper())
    if failed in ladder:
        idx = ladder.index(failed)
        ladder = ladder[idx + 1:] + ladder[:idx + 1]
    else:
        ladder = ladder[1:] + ladder[:1]
    payload = json.loads(
        _stream("https://www.youtube.com/watch?v=%s" % video_id, _cap_format(int(max_height)), ladder)
    )
    if payload.get("url"):
        _RESOLVE_CACHE[key] = [time.time(), payload]
    return json.dumps(payload)


def resolve_video(video_id, max_height=1080, video_url=None):
    """A muxed stream for the full-screen player, honouring the chosen resolution."""
    target = video_url or "https://www.youtube.com/watch?v=%s" % video_id
    return _stream(target, _cap_format(int(max_height)))


def resolve_video_dash(video_id, max_height=2160):
    """Separate video-only and audio-only streams so Media3 can merge them on the fly.

    YouTube only offers muxed (single-file) video up to 720p; everything above that -
    1080p, 1440p, 4K - exists only as a video-only track. Returning both lets the player
    combine them (MergingMediaSource) and actually show the chosen resolution.

    Falls back to a plain muxed stream when a separate pair is unavailable."""

    def job():
        target = "https://www.youtube.com/watch?v=%s" % video_id
        h = max(240, int(max_height))
        try:
            payload = _playback_payload(_extract_streams(target, "best", validate_height=h), h)
        except Exception:  # noqa: BLE001 - fall through to a plain muxed stream
            payload = {}
        if payload.get("video_url"):
            return payload
        return json.loads(_stream(target, _cap_format(h)))

    return _run(job)


def resolve_url(url, max_height=1080):
    """Playable stream(s) for any pasted link (YouTube, Instagram, ...). Returns a
    video-only + audio-only pair when the site separates them, otherwise a single muxed
    URL. Used by the Downloader tab's play button."""

    def job():
        link = str(url or "").strip()
        h = max(240, int(max_height))
        try:
            payload = _playback_payload(_extract_streams(link, "best", validate_height=h), h)
        except Exception:  # noqa: BLE001 - fall through to a plain muxed stream
            payload = {}
        if payload.get("video_url"):
            return payload
        return json.loads(_stream(link, _cap_format(h)))

    return _run(job)


def fetch(url, max_height=1080):
    """Metadata for a pasted link so the Downloader can show a preview and play button
    without downloading anything: title, thumbnail, duration, uploader, whether it has a
    video track, and the distinct video heights on offer."""

    def job():
        key = str(url)
        hit = _FETCH_CACHE.get(key)
        if hit is not None and time.time() - hit[0] < _FETCH_TTL:
            return hit[1]
        try:
            info = _extract_streams(str(url), "best")
        except Exception as exc:  # noqa: BLE001
            raise RuntimeError(str(exc) or "Could not read that link")

        heights = set()
        for f in info.get("formats") or []:
            height = f.get("height")
            if height and f.get("vcodec") not in (None, "none"):
                heights.add(int(height))

        result = {
            "url": info.get("webpage_url") or str(url),
            "title": info.get("title") or "",
            "uploader": info.get("uploader") or info.get("channel") or "",
            "thumbnail": info.get("thumbnail") or "",
            "duration": info.get("duration") or 0,
            "is_video": any(
                f.get("vcodec") not in (None, "none") for f in (info.get("formats") or [])
            ) or info.get("vcodec") not in (None, "none"),
            "heights": sorted(heights),
        }
        _FETCH_CACHE[key] = [time.time(), result]
        if len(_FETCH_CACHE) > 24:
            _FETCH_CACHE.pop(next(iter(_FETCH_CACHE)))
        return result

    return _run(job)


def _extract_streams(url, base_format, validate_height=None):
    """Extract and split video/audio for any URL, walking the client ladder until one
    yields streams that are actually playable. When [validate_height] is set, every
    candidate is probed through the exact payload [_playback_payload] would build, so a
    client that only produces 403 links is skipped instead of stopping the search."""
    import yt_dlp

    info = None
    last_error = None
    opts = dict(_device_opts(base_format), extract_flat=False)
    for client in _CLIENTS:
        try:
            with yt_dlp.YoutubeDL(_apply_client(opts, client)) as ydl:
                candidate = ydl.extract_info(str(url), download=False)
        except Exception as exc:  # noqa: BLE001 - try the next client
            last_error = exc
            continue
        if candidate is None:
            continue
        entries = [e for e in (candidate.get("entries") or []) if e]
        candidate = entries[0] if entries else candidate
        if validate_height is None or _payload_playable(
            _playback_payload(candidate, validate_height)
        ):
            info = candidate
            break

    if info is None:
        raise RuntimeError(str(last_error) or "Extraction failed")

    entries = [e for e in (info.get("entries") or []) if e]
    if entries:
        info = entries[0]
    return info



def _is_instagram(url):
    return "instagram.com" in str(url).lower()


def _split_downloaded(info):
    """(video_path, audio_path) for a finished yt-dlp extraction; either may be None.

    When yt-dlp downloaded a separate video+audio pair there is no ffmpeg on the device to
    merge them, so it leaves two files behind. Kotlin merges those with FFmpegKit."""
    downloads = info.get("requested_downloads") or []
    formats = info.get("requested_formats") or []
    video_path = None
    audio_path = None
    if downloads and formats and len(downloads) >= len(formats):
        for fmt, entry in zip(formats, downloads):
            path = entry.get("filepath")
            if not path or not os.path.exists(path):
                continue
            if fmt.get("vcodec") not in (None, "none") and video_path is None:
                video_path = path
            elif fmt.get("acodec") not in (None, "none") and audio_path is None:
                audio_path = path
    if video_path is None and audio_path is None:
        first = next((e.get("filepath") for e in downloads if e.get("filepath")), None)
        first = first or info.get("filepath")
        if first and os.path.exists(first):
            video_path = first
    return video_path, audio_path


def download_url(url, kind, token, outdir, max_height=1080):
    """Download any supported link (YouTube, Instagram, ...) into outdir.

    kind: "audio" grabs the best audio track, "video"/"auto" grabs the best single file
    up to [max_height]. Instagram photos have no video track, so an image URL is pulled
    from the page as a last resort. Progress goes to _PROGRESS under [token]."""

    def job():
        import yt_dlp

        link = str(url or "").strip()
        if not link.startswith(("http://", "https://")):
            raise RuntimeError("Enter a full http(s) link")

        cap = max(240, int(max_height))
        if kind == "audio":
            formats = ("bestaudio/best", "bestaudio", "best")
        else:
            # Prefer a separate video+audio pair so resolutions above the 720p muxed
            # ceiling survive; without ffmpeg yt-dlp leaves both files behind and the
            # Kotlin side merges them. Single-file formats are the fallback for sites that
            # only ever serve one muxed track (Instagram).
            formats = (
                "bestvideo[height<=%d][ext=mp4]+bestaudio[ext=m4a]" % cap,
                "bestvideo[height<=%d]+bestaudio" % cap,
                "best[height<=%d][ext=mp4]" % cap,
                "best[height<=%d]" % cap,
                "best[ext=mp4]",
                "best",
            )

        info = None
        last_error = None
        for fmt in formats:
            for client in _CLIENTS:
                opts = _apply_client(
                    dict(
                        _device_opts(fmt),
                        skip_download=False,
                        noplaylist=True,
                        outtmpl=os.path.join(str(outdir), "%(title).120s-%(id)s.%(ext)s"),
                        progress_hooks=[_progress_hook(str(token))],
                    ),
                    client,
                )
                try:
                    with yt_dlp.YoutubeDL(opts) as ydl:
                        info = ydl.extract_info(link, download=True)
                except Exception as exc:  # noqa: BLE001 - try the next client/format
                    _PROGRESS[str(token)] = {"status": "error", "error": str(exc)}
                    last_error = exc
                    info = None
                    continue
                break
            if info is not None:
                break

        if info is None:
            if _is_instagram(link):
                image = _download_instagram_image(link, str(outdir), str(token))
                if image:
                    return image
            raise RuntimeError("Download failed (%s)" % (last_error or "unknown"))

        video_path, audio_path = _split_downloaded(info)
        if video_path and audio_path and video_path != audio_path:
            _PROGRESS[str(token)] = {"status": "finished", "path": video_path}
            return {
                "merge": True,
                "video_path": video_path,
                "audio_path": audio_path,
                "title": info.get("title") or "",
                "ext": "mp4",
            }

        path = video_path or audio_path or info.get("filepath")
        if not path or not os.path.exists(path):
            raise RuntimeError("Download produced no file")

        _PROGRESS[str(token)] = {"status": "finished", "path": path, "title": info.get("title") or ""}
        return {
            "path": path,
            "title": info.get("title") or "",
            "ext": os.path.splitext(path)[1].lstrip(".") or "mp4",
        }

    return _run(job)


def _download_instagram_image(link, outdir, token):
    """Instagram photos: read the page's og:image and save it. Best effort - returns None
    when the page cannot be parsed."""
    try:
        import re
        import urllib.request

        req = urllib.request.Request(link, headers={"User-Agent": SEARCH_UA})
        with urllib.request.urlopen(req, timeout=10) as resp:
            html = resp.read().decode("utf-8", "replace")
        match = re.search(r'<meta[^>]+property="og:image"[^>]+content="([^"]+)"', html)
        if not match:
            return None
        image_url = match.group(1).replace("&amp;", "&")
        os.makedirs(outdir, exist_ok=True)
        dest = os.path.join(outdir, "instagram-%d.jpg" % int(time.time()))
        req2 = urllib.request.Request(image_url, headers={"User-Agent": SEARCH_UA})
        with urllib.request.urlopen(req2, timeout=15) as img, open(dest, "wb") as out:
            out.write(img.read())
        _PROGRESS[token] = {"status": "finished", "path": dest, "title": "Instagram photo"}
        return {"path": dest, "title": "Instagram photo", "ext": "jpg"}
    except Exception:  # noqa: BLE001 - best effort
        return None


def download_progress(token):
    """Small JSON for the progress poll; the download thread keeps this updated."""
    return json.dumps(_PROGRESS.get(str(token)) or {"status": "unknown"})


def download(video_id, kind, token, outdir, max_height=720):
    """Download a YouTube song/video by id. Delegates to download_url so the song/video
    paths share one client ladder and the same ffmpeg merge hand-off for high resolutions."""
    return download_url(
        "https://www.youtube.com/watch?v=%s" % video_id,
        kind,
        token,
        outdir,
        max_height,
    )


def _progress_hook(token):
    def hook(data):
        status = data.get("status")
        total = data.get("total_bytes") or data.get("total_bytes_estimate")
        entry = {
            "status": status,
            "downloaded": data.get("downloaded_bytes", 0),
            "total": total or 0,
            "path": (data.get("filename") or "") if status == "finished" else "",
        }
        if status == "error":
            entry["error"] = str(data.get("error") or "download failed")
        _PROGRESS[token] = entry

    return hook


def version():
    try:
        import yt_dlp

        return yt_dlp.version.__version__
    except Exception as exc:  # noqa: BLE001
        return "error: %s" % exc