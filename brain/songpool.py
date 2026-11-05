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
MAX_SONGS = 200000
# Deezer's related artists leave a small style within a step or two (Genge became Nigerian pop, Soft riddim Brazilian), so
# these styles are exactly their artists, and more songs come from more names here
GENGE = ["Jua Cali", "Juacali", "Nonini", "Nameless", "E-Sir", "Pili Pili", "Pilipili", "Wahu", "Mejja", "Longombas", "Kleptomaniax",
         "Big Pin", "Bigpin", "Deux Vultures", "Circuit & Jay A", "Jimwat", "P-Unit", "Amani", "Redsan", "Necessary Noize",
         "Necessary Noise", "Nazizi", "Prezzo", "Czars", "K-South", "Kalamashaka", "Gidi Gidi", "Gidigidi", "Mr. Googz", "Vinnie Banton",
         "Jaguar", "Madtraxx", "Kunguru", "Abbas Kubaff", "Hardstone", "Poxi Presha"]
# Old-school Kenyan songs named by Wikipedia (Genge, Boomba music, Kenyan hip-hop), Music in Africa, Mdundo and the Best of Kenyan
# Local Classics album. Many of these names find a stranger on Deezer, so an artist is only taken from one of their own songs.
GENGE_SONGS = [("Nonini", "Manzi wa Nairobi"), ("Nonini", "Moyoni"), ("Nonini", "Kadhaa"), ("Nonini", "We Kamu"),
               ("Jua Cali", "Ruka"), ("Jua Cali", "Bongo La Biashara"), ("Jua Cali", "Ngeli Ya Genge"), ("Jua Cali", "Kiasi"),
               ("Jua Cali", "Bidii Yangu"), ("Jua Cali", "Kwaheri"), ("Jua Cali", "Nipe Asali"), ("Pili Pili", "Morale"),
               ("Pili Pili", "Kamata Dame"), ("Jimwat", "Under 18"), ("Jimwat", "Sitoi Kitu Kidogo"), ("P-Unit", "Kare"),
               ("Kleptomaniax", "Chini ya Maji"), ("Kleptomaniax", "Tuendelee"), ("Nameless", "Ninanoki"), ("Nameless", "Sinzia"),
               ("Nameless", "Holiday"), ("E-Sir", "Boomba Train"), ("E-Sir", "Moss Moss"), ("E-Sir", "Leo Ni Leo"),
               ("Amani", "Talk to You"), ("Amani", "Bad Boy"), ("Wahu", "Sitishiki"), ("Longombas", "Vuta Pumz"),
               ("Big Pin", "Natafuta"), ("Big Pin", "Talk To You"), ("Mejja", "Landlord"), ("Mejja", "Siaka"), ("Mejja", "Chini Chini"), ("Redsan", "Ma Babie"), ("Redsan", "Calling Out"),
               ("Necessary Noize", "Bless Ma Room"), ("Necessary Noize", "Tension"), ("Necessary Noize", "Kenyan Gal"),
               ("Nazizi", "Gai Fafa"), ("Prezzo", "Let's Get Down"), ("Czars", "Amka Ukatike"), ("K-South", "Tabia Mbaya"),
               ("K-South", "Nairoberry"), ("K-South", "Kapuka"), ("Kalamashaka", "Tafsiri Hii"), ("Gidi Gidi", "Unbwogable"),
               ("Gidi Gidi", "Ting Badi Malo"), ("Hardstone", "Uhiki"), ("Poxi Presha", "Dhako Kelo"), ("Jaguar", "Kigeugeu"),
               ("Mr. Googz", "Githurai"), ("Deux Vultures", "Monalisa"), ("Madtraxx", "Get Down"), ("Abbas Kubaff", "Makanga")]
# Congolese rumba by era (Koffi Olomide with today's), each artist checked on Deezer
RUMBA_OLD = ["Franco Luambo", "Franco Et Le TP OK Jazz", "Tabu Ley Rochereau", "Papa Wemba", "Madilu System", "Sam Mangwana", "Pepe Kalle", "M'bilia Bel", "Simaro Lutumba", "Les Wanyika", "Orchestra Super Mazembe", "Samba Mapangala", "Dr. Nico", "Le Grand Kalle", "Josky Kiambukuta", "Zaiko Langa-Langa", "Awilo Longomba"]
RUMBA_NEW = ["Koffi Olomide", "Fally Ipupa", "Ferre Gola", "Heritier Wata", "Werrason", "JB Mpiana", "Fabregas le Metis Noir", "Gaz Mawete", "Robinio Mundibu"]
AMAPIANO = ["Kabza De Small", "DJ Maphorisa", "Focalistic", "Major League DJz", "Uncle Waffles", "Tyler ICU", "Vigro Deep",
            "Mellow & Sleazy", "DBN Gogo", "Young Stunna", "Kamo Mphela", "Sha Sha", "Lady Du", "MFR Souls", "De Mthuda",
            "Busta 929", "Daliwonga", "Mas Musiq", "Felo Le Tee", "Myztro", "Ch'cco", "Scotts Maphuma", "TitoM", "Yuppe",
            "Nkosazana Daughter", "Boohle", "Semi Tee", "Kabelo Sings", "Sir Trill", "Musa Keys", "Mr JazziQ", "Reece Madlisa",
            "Zuma", "Bassie", "Pabi Cooper", "Dinho", "Stakev", "Kelvin Momo", "Shaun101", "Ntokzin"]
BONGO = ["Diamond Platnumz", "Harmonize", "Rayvanny", "Alikiba", "Mbosso", "Zuchu", "Nandy", "Jux", "Marioo", "Jay Melody",
         "Barnaba", "Lava Lava", "Aslay", "Ben Pol", "Vanessa Mdee", "Lady Jaydee", "Ommy Dimpoz", "Darassa", "Joh Makini",
         "Professor Jay", "AY", "Mwana FA", "Juma Nature", "Shilole", "Queen Darleen", "Maua Sama", "Aika & Nahreel",
         "Navy Kenzo", "Mabantu", "Young Lunya", "Billnass", "G Nako", "Ibraah", "Anjella", "Abigail Chams"]
SOCA = ["Machel Montano", "Bunji Garlin", "Destra Garcia", "Kes", "Iwer George", "Alison Hinds", "Patrice Roberts",
        "Farmer Nappy", "Voice", "Skinny Fabulous", "Lyrikal", "Mr Killa", "Nadia Batson", "Fay-Ann Lyons", "Shurwayne Winchester",
        "Rupee", "Kevin Lyttle", "Krosfyah", "Square One", "Edwin Yearwood", "Olatunji", "Preedy", "Problem Child",
        "Ricardo Drue", "Jadel", "Erphaan Alves", "Blaxx", "Ultimate Rejects", "Superblue", "Bunji", "Peter Ram"]
# style -> Deezer playlists named after it, and Deezer's chart id for the broad genres
STYLES = {
    "amapiano": {"artists": AMAPIANO},
    "bongo": {"artists": BONGO},
    "genge": {"artists": GENGE, "songs": GENGE_SONGS},
    "rumba_old": {"artists": RUMBA_OLD},
    "rumba_new": {"artists": RUMBA_NEW},
    "dancehall": {"playlists": ["dancehall"]},
    "roots": {"playlists": ["roots reggae"]},
    "soft": {"playlists": ["one drop riddim", "lovers rock reggae"]},
    "soca": {"artists": SOCA},
    "afro": {"chart": 2},
    "rap": {"chart": 116},
    "rnb": {"chart": 165},
    "pop": {"chart": 132},
    "soul": {"chart": 169},
    "dance": {"chart": 113},
}
REGGAE = {"dancehall", "roots", "soft"}
CLOSED = {"genge", "amapiano", "bongo", "soca", "rumba_old", "rumba_new"}          # exactly their artists: no related artists

songs = {}                 # key -> song
lock = threading.Lock()
busy_until = [0.0]         # the TV is being answered: the walk waits
state = {"started": False, "error": "", "saved": 0}


def norm(s):
    import unicodedata
    s = unicodedata.normalize("NFD", s.lower())
    return re.sub(r"[^\w]", "", "".join(c for c in s if not unicodedata.combining(c)), flags=re.UNICODE)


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
    for artist, title in cfg.get("songs", []):
        for t in items(dz("/search?limit=10&q=" + requests.utils.quote(f"{artist} {title}"))):
            if norm(artist) in norm(t["artist"]["name"]) and norm(title) in norm(t["title"]):
                tracks.append(t)
                artists.add(t["artist"]["id"])
                break
    for artist in dict.fromkeys(a for a, _ in cfg.get("songs", [])):         # Deezer's search misses songs it has: look in each namesake's own
        titles = [norm(t) for a, t in cfg["songs"] if a == artist]
        for hit in items(dz("/search/artist?limit=5&q=" + requests.utils.quote(artist))):
            if norm(artist) in norm(hit["name"]) and any(t in norm(s["title"]) for t in titles for s in items(dz(f"/artist/{hit['id']}/top?limit=100"))):
                artists.add(hit["id"])
    for name in [] if "songs" in cfg else cfg.get("artists", []):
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
    # a chart style is exactly Deezer's genre: soul's related artists reach jazz (Al Jarreau, then Art Blakey, Monk)
    gid = album_genre(full)
    if "chart" in STYLES.get(style, {}) and gid != STYLES[style]["chart"]:
        return None
    year = year_of(full)
    if too_new(style, year, full.get("title", ""), (full.get("artist") or {}).get("name", "")):
        return None
    a = analyze_audio(full["preview"])
    if not a or not a.get("bpm"):
        return None
    album = (full.get("album") or {}).get("title", "") or (t.get("album") or {}).get("title", "")
    return {"title": full["title"], "artist": full["artist"]["name"], "isrc": full["isrc"], "style": style,
            "album": album, "riddim": riddim_of(album), "duration": full.get("duration", 0), "rank": full.get("rank", 0),
            "bpm": real_tempo(a["bpm"], style), "measured": a["bpm"], "deezer_bpm": full.get("bpm", 0), "key": a["key"],
            "energy": a["energy"], "drums": a.get("drums"), "genre": gid, "year": year}


# Old-school styles: an artist's top songs reach their later work (Amani's "Bando Diaries" played as Genge). Songs released
# after this year are left out, except the ones named in the style's own song list (a classic re-released on a new compilation)
OLD_UNTIL = {"genge": 2015}


def year_of(full):
    d = full.get("release_date") or (full.get("album") or {}).get("release_date") or ""
    return int(d[:4]) if d[:4].isdigit() else 0


def named(style, title, artist):
    return any(norm(a) in norm(artist) and norm(t) in norm(title) for a, t in STYLES.get(style, {}).get("songs", []))


def too_new(style, year, title, artist):
    return style in OLD_UNTIL and year > OLD_UNTIL[style] and not named(style, title, artist)


def check_years():
    """Songs of an old-school style kept before years were checked: each one's year looked up once; later ones go."""
    with lock:
        todo = [(k, s["isrc"], s["style"], s["title"], s["artist"]) for k, s in songs.items() if s["style"] in OLD_UNTIL and "year" not in s]
    gone = 0
    for k, isrc, style, title, artist in todo:
        full = dz(f"/track/isrc:{isrc}")
        if not full:
            continue
        y = year_of(full)
        with lock:
            if k not in songs:
                continue
            if too_new(style, y, title, artist):
                del songs[k]; gone += 1
            else:
                songs[k]["year"] = y
    state["too_new"] = state.get("too_new", 0) + gone


def album_genre(full):
    """Deezer's genre for a track's album (0 unknown)."""
    aid = (full.get("album") or {}).get("id")
    return (dz(f"/album/{aid}") or {}).get("genre_id", 0) if aid else 0


def check_genres():
    """Songs of a chart style kept before genres were checked: each one's album genre looked up once; others go."""
    with lock:
        todo = [(k, s["isrc"], s["style"]) for k, s in songs.items() if "chart" in STYLES.get(s["style"], {}) and "genre" not in s]
    gone = 0
    for k, isrc, style in todo:
        full = dz(f"/track/isrc:{isrc}")
        if not full:
            continue
        gid = album_genre(full)
        with lock:
            if k not in songs:
                continue
            if gid and gid != STYLES[style]["chart"]:
                del songs[k]; gone += 1
            else:
                songs[k]["genre"] = gid
    state["cleaned"] = state.get("cleaned", 0) + gone


def belongs(style, artist):
    """Whether an artist is of a style: a small style's own list, for reggae anyone on a riddim of the catalogue."""
    import riddims
    a = norm(artist)
    if not a or a == "riddim":
        return False
    if style in CLOSED:
        names = riddims.artist_names("soca") if style == "soca" else set()
        return any(norm(n) in a for n in STYLES[style]["artists"]) or a in names
    if style in REGGAE:
        return a in riddims.artist_names("reggae") or a in riddims.artist_names("dancehall")
    return True


def clean():
    """Songs that don't belong to their style go (the catalogue has to be well under way to judge reggae by it)."""
    import riddims
    with riddims.lock:
        enough = len(riddims.riddims) >= 500
    with lock:
        bad = [k for k, s in songs.items() if (s["style"] in CLOSED or enough) and not belongs(s["style"], s["artist"])]
        for k in bad:
            del songs[k]
    state["cleaned"] = state.get("cleaned", 0) + len(bad)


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
    clean()
    threading.Thread(target=lambda: (check_genres(), check_years()), daemon=True).start()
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
                queues[style] += items(dz(f"/artist/{aid}/top?limit={100 if style in CLOSED else 10}"))
                if style not in CLOSED and len(artists[style]) < 200:
                    artists[style] += [a["id"] for a in items(dz(f"/artist/{aid}/related?limit=5"))]
            while queues[style]:
                t = queues[style].pop()
                k = key_of(t.get("title", ""), t.get("artist", {}).get("name", ""))
                if k in songs or not belongs(style, t.get("artist", {}).get("name", "")):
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
        if time.time() - saved_at > max(SAVE_EVERY_S, len(songs) / 20):                    # the whole file goes up each time: less often as it grows
            clean()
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
    return {"songs": sum(counts.values()), "styles": counts, "saved": state["saved"], "stored": state.get("stored", False), "refills": state.get("refills", 0), "cleaned": state.get("cleaned", 0), "error": state["error"]}


def query(style, lo, hi, limit=200):
    """Songs of a style between two tempos (0: any), a random spread so sets differ."""
    with lock:
        hits = [s for s in songs.values() if s["style"] == style and (not lo or s["bpm"] >= lo) and (not hi or s["bpm"] <= hi)
                and not too_new(style, s.get("year", 0), s["title"], s["artist"])]
    random.shuffle(hits)
    return hits[:limit]
