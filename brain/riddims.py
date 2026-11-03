"""
The riddim catalogue: every riddim with its own tracklist, tempo, key and style, so a song is only ever on a riddim because
a riddim's tracklist says so (not because a Deezer or Spotify album title looked like it).

The source is Riddim World's database (riddimsworld.com, allowed by its robots.txt): its most popular lists first, then
year by year, one page at a time and slowly. Each cut is then matched to Deezer for its ISRC, the exact recording, so the
TV needs one Spotify look-up when it's about to play. Kept beside the song pool in the private dataset.
"""
import html
import json
import re
import threading
import time

import requests

import songpool

BASE = "https://riddimsworld.com/"
FILE = "riddims.jsonl"
UA = {"User-Agent": "Mozilla/5.0 (BizzfyTV personal riddim catalogue)"}
PAGE_DELAY_S = 4
SAVE_EVERY_S = 300
TOP_LISTS = ["top-old-school", "top-modern", "featured", "riddim-driven", "greensleeves", "hardcore-dancehall"]
# the riddim era most sets draw on first, then the rest
YEARS = list(range(2015, 1999, -1)) + list(range(2016, 2027)) + list(range(1999, 1969, -1))
LINK = re.compile(r'href="https://riddimsworld\.com/((?:\d{4}[a-z-]*/)?[a-z0-9-]*riddim[a-z0-9-]*)/?"')
NOT_RIDDIMS = {"riddim-driven", "licensing-agreement-for-promotional-riddim-downloads"}

riddims = {}               # slug -> riddim
names_memo = {}
lock = threading.Lock()
state = {"started": False, "error": "", "pages": 0, "queue": 0, "matched": 0}


def fetch(path):
    time.sleep(PAGE_DELAY_S)
    r = requests.get(BASE + path, headers=UA, timeout=30)
    return r.text if r.status_code == 200 else ""


def cuts_in(page):
    """The tracklist from the page's structured data: [(artist, title)]."""
    out = []
    for block in re.findall(r'<script[^>]*application/ld\+json[^>]*>(.*?)</script>', page, re.S):
        try:
            data = json.loads(block)
        except Exception:
            continue
        stack = [data]
        while stack:
            o = stack.pop()
            if isinstance(o, list):
                stack += o
            elif isinstance(o, dict):
                if o.get("@type") == "MusicRecording" and o.get("name"):
                    who = o.get("byArtist") or {}
                    out.append((html.unescape((who.get("name") if isinstance(who, dict) else "") or ""), html.unescape(o["name"])))
                stack += [v for v in o.values() if isinstance(v, (list, dict))]
    return list(dict.fromkeys(out))


def parse(slug, page):
    text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", re.sub(r"<(script|style).*?</\1>", " ", page, flags=re.S)))
    cuts = cuts_in(page)
    if len(cuts) < 3:
        return None
    title = html.unescape(re.search(r"<title>(.*?)</title>", page, re.S).group(1)).strip()
    name = re.sub(r"\s*[\(–—|-].*$", "", title).strip()
    bpm = re.search(r"\b(\d{2,3}) BPM\b(?:\W+(\d{1,2}[AB])\b)?", text)
    year = re.search(r"Riddim year:\s*(\d{4})", text)
    style = re.search(r"Style:\s*([A-Za-z]+)", text)
    return {"slug": slug, "name": name, "year": int(year.group(1)) if year else 0, "style": style.group(1).lower() if style else "",
            "bpm": int(bpm.group(1)) if bpm else 0, "key": bpm.group(2) if bpm else None, "cuts": [{"artist": a, "title": t} for a, t in cuts]}


def match(r):
    """Each cut's exact recording on Deezer: found only when the title and the artist both agree."""
    done = 0
    for c in r["cuts"]:
        if "isrc" in c:
            continue
        c["isrc"] = ""
        lead = re.split(r",| & | feat| ft\.| x ", c["artist"], flags=re.I)[0].strip()
        hits = songpool.items(songpool.dz("/search?limit=5&q=" + requests.utils.quote(f"{lead} {c['title']}")))
        bare = lambda s: songpool.norm(re.sub(r"\(.*?\)|\[.*?\]| - .*$", "", s))
        title = bare(c["title"])
        for h in hits:
            if songpool.norm(lead) in songpool.norm(h["artist"]["name"]) and title and title == bare(h["title"]):
                full = songpool.dz(f"/track/{h['id']}")
                if full and full.get("isrc"):
                    c["isrc"] = full["isrc"]
                    c["deezer"] = h["id"]
                    done += 1
                break
    return done


def load(token):
    from huggingface_hub import hf_hub_download
    try:
        path = hf_hub_download(songpool.REPO, FILE, repo_type="dataset", token=token, force_download=True)
    except Exception:
        return
    with open(path, encoding="utf-8") as f:
        for line in f:
            r = json.loads(line)
            riddims[r["slug"]] = r


def save(token):
    from huggingface_hub import upload_file
    with lock:
        lines = [json.dumps(r, ensure_ascii=False) for r in riddims.values()]
    path = "/tmp/" + FILE
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    upload_file(path_or_fileobj=path, path_in_repo=FILE, repo_id=songpool.REPO, repo_type="dataset", token=token,
                commit_message=f"{len(lines)} riddims")


def walk(token):
    if token:
        load(token)
    saved_at = time.time()
    seen = set(riddims)
    for lst in TOP_LISTS + [f"database/{y}-riddims-list" for y in YEARS]:
        page = fetch(lst + "/")
        state["pages"] += 1
        slugs = [s for s in dict.fromkeys(LINK.findall(page)) if s not in NOT_RIDDIMS and s not in seen]
        state["queue"] = len(slugs)
        for slug in slugs:
            seen.add(slug)
            state["queue"] -= 1
            try:
                r = parse(slug, fetch(slug + "/"))
                state["pages"] += 1
                if not r or r["style"] not in ("dancehall", "reggae", "soca"):
                    continue
                state["matched"] += match(r)
                with lock:
                    riddims[slug] = r
            except Exception as e:
                state["error"] = str(e)[:200]
            if token and time.time() - saved_at > SAVE_EVERY_S:
                try:
                    save(token)
                    state["error"] = ""
                except Exception as e:
                    state["error"] = str(e)[:200]
                saved_at = time.time()


def start(token):
    if state["started"]:
        return

    def run():
        try:
            walk(token)
        except Exception as e:
            state["error"] = str(e)[:200]

    state["started"] = True
    threading.Thread(target=run, daemon=True).start()


def artist_names(style):
    """Everyone on a riddim of this style in the catalogue (normalised), kept for a minute."""
    now = time.time()
    cached = names_memo.get(style)
    if cached and now - cached[0] < 60:
        return cached[1]
    names = set()
    with lock:
        for r in riddims.values():
            if r["style"] == style:
                for c in r["cuts"]:
                    for part in re.split(r",| & | feat\.?| ft\.?| x | and ", c["artist"], flags=re.I):
                        names.add(songpool.norm(part))
    names.discard("")
    names_memo[style] = (now, names)
    return names


def stats():
    with lock:
        n = len(riddims)
        cuts = sum(len(r["cuts"]) for r in riddims.values())
    return {"riddims": n, "cuts": cuts, "matched": state["matched"], "pages": state["pages"], "error": state["error"]}


def search(name, limit=20):
    """Riddims whose name has these words, names starting with them first, then the most playable songs."""
    q = songpool.norm(name)
    if len(q) < 2:
        return []
    with lock:
        hits = [r for r in riddims.values() if q in songpool.norm(r["name"])]
    hits.sort(key=lambda r: (not songpool.norm(r["name"]).startswith(q), -sum(1 for c in r["cuts"] if c.get("isrc"))))
    return hits[:limit]


def query(style, lo, hi, limit=50):
    """Riddims of a style between two tempos, the ones with the most playable cuts first."""
    with lock:
        hits = [r for r in riddims.values() if (not style or r["style"] == style) and r["bpm"] and (not lo or r["bpm"] >= lo) and (not hi or r["bpm"] <= hi)]
    hits.sort(key=lambda r: -sum(1 for c in r["cuts"] if c.get("isrc")))
    return hits[:limit]


def of_song(title, artist):
    """The riddims whose tracklist has this song."""
    same = lambda s: songpool.norm(re.sub(r"\(.*?\)|\[.*?\]| - .*$", "", s).replace("&", "and"))
    t = same(title)
    a = songpool.norm(re.split(r",| & | feat| ft\.", artist, flags=re.I)[0])
    with lock:
        return [r for r in riddims.values() if any(same(c["title"]) == t and a in songpool.norm(c["artist"]) for c in r["cuts"])]
