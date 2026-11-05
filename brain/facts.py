"""
A line the DJ can say about the song playing: one short fact about the artist, the song or its time and place, from
Wikipedia (public, free) and put in a radio DJ's words by the AI. The AI is only given what Wikipedia says and may not
add to it; with no page that is clearly about the artist or song, there is no line (the DJ says nothing rather than
something made up).
"""
import json
import re
import threading
import time

import requests

import aidj

UA = {"User-Agent": "BizzfyTV-DJ-brain/1.0 (personal TV launcher; facts for a home DJ)"}
WIKI = "https://en.wikipedia.org"
MUSIC = re.compile(r"\b(musician|singer|rapper|songwriter|band|group|duo|artist|recording|DJ|producer|hip hop|genge|"
                   r"reggae|song|single|album|music)\b", re.I)

lock = threading.Lock()
quiet_until = [0.0]   # Wikipedia said "too many requests": no look-ups until then
lines = {}        # "artist|title" -> the line ("" when there was nothing to say)
said = {}         # artist -> lines already made for their other songs (not said twice)


def norm(s):
    return re.sub(r"[^a-z0-9]", "", (s or "").lower())


def get(url, **kw):
    """A Wikipedia request, paced (one every 0.5 s) and held off for 10 minutes after a 429."""
    if time.time() < quiet_until[0]:
        return None
    time.sleep(0.5)
    r = requests.get(url, headers=UA, timeout=10, **kw)
    if r.status_code == 429:
        quiet_until[0] = time.time() + 600
        return None
    return r


def summary(title):
    try:
        r = get(f"{WIKI}/api/rest_v1/page/summary/{requests.utils.quote(title.replace(' ', '_'))}")
        if r is None or r.status_code != 200:
            return None
        j = r.json()
        return None if j.get("type") == "disambiguation" else j
    except Exception:
        return None


def search(q, n=5):
    try:
        r = get(f"{WIKI}/w/api.php", params={"action": "query", "list": "search", "srsearch": q, "srlimit": n, "format": "json"})
        if r is None:
            return []
        return [h["title"] for h in r.json().get("query", {}).get("search", [])]
    except Exception:
        return []


def artist_page(artist):
    """The artist's own page: its title is the artist's name (maybe with "(musician)"), and it's about music."""
    a = norm(artist)
    hits = search(f"{artist} Kenyan musician")
    for t in hits or search(artist):
        if norm(re.sub(r"\s*\(.*?\)", "", t)) != a:
            continue
        s = summary(t)
        if s and MUSIC.search(s.get("extract", "")):
            return s
    return None


def song_page(title, artist):
    """The song's own page: titled the song, and naming the artist."""
    tn = norm(title); an = norm(artist)
    for t in search(f"\"{title}\" {artist} song", 3):
        if not norm(t).startswith(tn):
            continue
        s = summary(t)
        if s and an in norm(s.get("extract", "")):
            return s
    return None


SYSTEM = (
    "You are a warm, upbeat Kenyan radio DJ talking briefly over the music. You are given what Wikipedia says about the "
    "artist (and maybe the song). Pick ONE interesting fact from it - about the artist, the song, or that era of Kenyan "
    "music or where it was made - and say it in one or two short spoken sentences, at most 30 words, naming the artist. "
    "Use ONLY facts stated in the text: never add a date, number, award, place or claim that is not in it. Do not mention "
    "Wikipedia. Avoid the facts in 'already said'. If nothing in the text is interesting enough, give an empty line. "
    'Reply as JSON: {"line": "..."}'
)


def fact(title, artist, style=""):
    """The line for a song ("" for none). Kept, so a song's line is looked up once."""
    first = re.split(r",|&| feat| x ", artist or "", flags=re.I)[0].strip()
    k = f"{norm(first)}|{norm(title)}"
    with lock:
        if k in lines:
            return lines[k]
    if time.time() < quiet_until[0]:
        return ""                                            # Wikipedia holding us off: nothing now, not kept
    a = artist_page(first)
    s = song_page(title, first) if a else None
    text = ""
    if s:
        text += f"About the song \"{s.get('title')}\":\n{s.get('extract', '')}\n\n"
    if a:
        text += f"About {a.get('title')}:\n{a.get('extract', '')}\n"
    line = ""
    if text:
        with lock:
            before = list(said.get(norm(first), []))
        user = f"Song playing: \"{title}\" by {first} ({style or 'Kenyan music'}).\n\n{text}\nAlready said: {json.dumps(before)}"
        try:
            r = aidj.ask(SYSTEM, user)
            m = re.search(r"\{.*\}", r, re.S)
            line = (json.loads(m.group(0)).get("line") if m else "") or ""
            line = line.strip().strip('"')
            if len(line.split()) > 40 or "wikipedia" in line.lower():
                line = ""
        except Exception:
            return ""                                        # the AI didn't answer: not kept, tried again next time
    with lock:
        lines[k] = line
        if line:
            said.setdefault(norm(first), []).append(line)
    return line
