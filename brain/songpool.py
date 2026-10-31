"""
The song pool: the DJ's library, built here so the TV only chooses and Spotify is only asked for the song about to play.

A background thread walks Deezer style by style (top playlists, a style's own artists, riddim albums, then each artist's
top songs and related artists), measures every song from its 30-second preview and keeps it, with its ISRC (the exact
recording: one Spotify look-up when it's about to play). The pool lives in a private Hugging Face dataset, so it survives
the Space restarting; the walk picks up where it stopped and gives way whenever the TV is asking for an analysis.
"""
import json
import os
import random
import re
import threading
import time

import numpy as np
import requests

REPO = "Brianbizz/bizzfy-dj-pool"
FILE = "pool.jsonl"
UA = {"User-Agent": "BizzfyTV-DJ-brain/1.0 (personal TV launcher)"}
SAVE_EVERY_S = 300
MAX_SONGS = 20000
GENGE = ["Jua Cali", "Nonini", "Nameless", "E-Sir", "Pilipili", "Wahu", "Mejja", "Longombas", "Kleptomaniax", "Big Pin",
         "Deux Vultures", "Circuit & Jay A"]
# style -> Deezer playlists named after it, and Deezer's chart id for the broad genres
STYLES = {
    "amapiano": {"playlists": ["amapiano"]},
    "bongo": {"playlists": ["bongo flava"]},
    "genge": {"artists": GENGE},
    "dancehall": {"playlists": ["dancehall"]},
    "roots": {"playlists": ["roots reggae"]},
    "soft": {"playlists": ["one drop riddim", "lovers rock reggae"]},
    "soca": {"playlists": ["soca"]},
    "afro": {"chart": 2},
    "rap": {"chart": 116},
    "rnb": {"chart": 165},
    "pop": {"chart": 132},
    "soul": {"chart": 169},
    "dance": {"chart": 113},
}
REGGAE = {"dancehall", "roots", "soft"}

songs = {}                 # key -> song
lock = threading.Lock()
busy_until = [0.0]         # the TV is being answered: the walk waits
state = {"started": False, "error": "", "saved": 0}


def norm(s):
    return re.sub(r"[^\w]", "", s.lower(), flags=re.UNICODE)


def key_of(title, artist):
    return norm(re.sub(r"\(.*?\)|\[.*?\]| - .*$", "", title)) + "|" + norm(artist)


def dz(path):
    for attempt in range(3):
        try:
            r = requests.get("https://api.deezer.com" + path, headers=UA, timeout=20).json()
            if "error" in r:
                if r["error"].get("code") == 4:      # quota: 50 requests in 5 s
                    time.sleep(6)
                    continue
                return None
            return r
        except Exception:
            time.sleep(3)
    return None


def items(o):
    return (o or {}).get("data") or []


def riddim_of(album):
    m = re.search(r"([\w'&. -]*?\briddim\b)", album or "", re.I)
    return m.group(1).strip().title() if m else None


def real_tempo(bpm, style):
    """A reggae song read at 105-150 is the skank or dancehall's 3-3-2 taken for the beat: 4/3 of its real tempo."""
    return round(bpm * 0.75, 2) if style in REGGAE and 105 <= bpm <= 150 else bpm


def load(hf_token):
    if not hf_token:
        return
    from huggingface_hub import create_repo, hf_hub_download
    create_repo(REPO, repo_type="dataset", private=True, exist_ok=True, token=hf_token)
    try:
        path = hf_hub_download(REPO, FILE, repo_type="dataset", token=hf_token, force_download=True)
    except Exception:
        return
    with open(path, encoding="utf-8") as f:
        for line in f:
            s = json.loads(line)
            songs[key_of(s["title"], s["artist"])] = s


def save(hf_token):
    if not hf_token:
        return
    from huggingface_hub import upload_file
    with lock:
        lines = [json.dumps(s, ensure_ascii=False) for s in songs.values()]
    path = "/tmp/" + FILE
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    upload_file(path_or_fileobj=path, path_in_repo=FILE, repo_id=REPO, repo_type="dataset", token=hf_token,
                commit_message=f"{len(lines)} songs")
    state["saved"] = len(lines)


def seeds(style):
    """Deezer tracks (brief) to start a style from, plus artist ids to widen it with."""
    cfg = STYLES[style]
    tracks, artists = [], set()
    for word in cfg.get("playlists", []):
        found = items(dz("/search/playlist?limit=8&q=" + requests.utils.quote(word)))
        named = [p for p in found if word in p.get("title", "").lower()] or found
        for p in named[:3]:
            tracks += items(dz(f"/playlist/{p['id']}/tracks?limit=100"))
    if "chart" in cfg:
        tracks += items(dz(f"/chart/{cfg['chart']}/tracks?limit=100"))
    for name in cfg.get("artists", []):
        hits = items(dz("/search/artist?limit=5&q=" + requests.utils.quote(name)))
        hit = next((a for a in hits if norm(a["name"]) == norm(name)), hits[0] if hits else None)
        if hit:
            artists.add(hit["id"])
    if style in REGGAE:                                  # riddim albums: a riddim's songs share one tempo
        for album in items(dz("/search/album?limit=25&q=riddim")):
            for t in items(dz(f"/album/{album['id']}/tracks?limit=25")):
                t["album"] = album
                tracks.append(t)
    for t in tracks:
        if t.get("artist", {}).get("id"):
            artists.add(t["artist"]["id"])
    return tracks, artists


def measure(t, style, analyze_audio):
    """A brief Deezer track -> a pool song, or None."""
    full = dz(f"/track/{t['id']}")
    if not full or not full.get("isrc") or not full.get("preview"):
        return None
    a = analyze_audio(full["preview"])
    if not a or not a.get("bpm"):
        return None
    album = (full.get("album") or {}).get("title", "") or (t.get("album") or {}).get("title", "")
    return {"title": full["title"], "artist": full["artist"]["name"], "isrc": full["isrc"], "style": style,
            "album": album, "riddim": riddim_of(album), "duration": full.get("duration", 0), "rank": full.get("rank", 0),
            "bpm": real_tempo(a["bpm"], style), "measured": a["bpm"], "deezer_bpm": full.get("bpm", 0), "key": a["key"],
            "energy": a["energy"], "drums": a.get("drums")}


def agree_riddims():
    """One instrumental, one tempo: each riddim's songs take the tempo most of them read."""
    groups = {}
    with lock:
        for s in songs.values():
            if s.get("riddim"):
                groups.setdefault(norm(s["riddim"]), []).append(s)
        for group in groups.values():
            if len(group) < 3:
                continue
            bpms = [s["bpm"] for s in group]
            best = max(bpms, key=lambda c: sum(abs(b / c - 1) < 0.02 for b in bpms))
            if 105 <= best <= 150:
                best = round(best * 0.75, 2)
            for s in group:
                s["bpm"] = best


def refill(queues, artists):
    """More to measure: the riddim catalogue's matched cuts, the playlists again, and the artists of songs already kept."""
    import riddims
    added = 0
    with riddims.lock:
        cuts = [(r["style"], c) for r in riddims.riddims.values() for c in r["cuts"] if c.get("deezer")]
    for style, c in cuts:
        k = key_of(c["title"], c["artist"])
        if k not in songs:
            target = "soft" if style == "reggae" else style
            queues[target].append({"id": c["deezer"], "title": c["title"], "artist": {"name": c["artist"]}})
            added += 1
    for style in STYLES:
        tracks, found = seeds(style)
        queues[style] += tracks
        artists[style] = list(found)
        added += len(tracks) + len(found)
        random.shuffle(queues[style])
    return added


def walk(analyze_audio, hf_token):
    load(hf_token)
    queues = {}                                          # style -> tracks waiting
    artists = {}                                         # style -> artist ids not widened yet
    for style in STYLES:
        queues[style], found = seeds(style)
        artists[style] = list(found)
        random.shuffle(queues[style])
    saved_at = time.time()
    while True:
        worked = False
        for style in STYLES:                             # a song of each style in turn
            while time.time() < busy_until[0]:
                time.sleep(2)
            if len(songs) >= MAX_SONGS:
                time.sleep(3600)
            if not queues[style] and artists[style]:
                aid = artists[style].pop()
                queues[style] += items(dz(f"/artist/{aid}/top?limit=10"))
                if len(artists[style]) < 200:
                    artists[style] += [a["id"] for a in items(dz(f"/artist/{aid}/related?limit=5"))]
            while queues[style]:
                t = queues[style].pop()
                k = key_of(t.get("title", ""), t.get("artist", {}).get("name", ""))
                if k in songs:
                    continue
                worked = True
                try:
                    s = measure(t, style, analyze_audio)
                except Exception as e:
                    state["error"] = str(e)[:200]
                    s = None
                if s:
                    with lock:
                        songs[k] = s
                break
        if time.time() - saved_at > SAVE_EVERY_S:
            agree_riddims()
            try:
                save(hf_token)
                state["error"] = ""
            except Exception as e:
                state["error"] = str(e)[:200]
            saved_at = time.time()
        if not worked:                                   # the walk ran dry: new ground, or wait and look again
            state["refills"] = state.get("refills", 0) + 1
            added = refill(queues, artists)
            if not added:
                time.sleep(600)


def start(analyze_audio):
    token = os.environ.get("HF_TOKEN", "")               # the Space's secret; without it the pool stays in memory
    if state["started"]:
        return
    state["stored"] = bool(token)

    def run():
        try:
            walk(analyze_audio, token)
        except Exception as e:
            state["error"] = str(e)[:200]

    state["started"] = True
    threading.Thread(target=run, daemon=True).start()


def stats():
    counts = {}
    with lock:
        for s in songs.values():
            counts[s["style"]] = counts.get(s["style"], 0) + 1
    return {"songs": sum(counts.values()), "styles": counts, "saved": state["saved"], "stored": state.get("stored", False), "refills": state.get("refills", 0), "error": state["error"]}


def query(style, lo, hi, limit=200):
    """Songs of a style between two tempos (0: any), a random spread so sets differ."""
    with lock:
        hits = [s for s in songs.values() if s["style"] == style and (not lo or s["bpm"] >= lo) and (not hi or s["bpm"] <= hi)]
    random.shuffle(hits)
    return hits[:limit]
