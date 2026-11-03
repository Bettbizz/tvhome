"""
The AI DJ's judgement: before each pick, the TV sends what's playing and its best few candidates (already within its
rules: tempo, key, genre), and a language model chooses one the way a selector would, with your notes in mind.

Providers by the Space's secrets (you add them; nothing here holds a key), tried in this order until one answers:
  GROQ_KEY       Groq (free tier, fast)
  GEMINI_KEY     Google Gemini (free tier)
  ANTHROPIC_KEY  Claude (paid)
  GROQ_MODEL / GEMINI_MODEL / ANTHROPIC_MODEL  optional; each has a default below
With no key it answers {"error": ...} and the TV keeps its own pick. Your notes ("feedback") are kept in the private
dataset beside the song pool, so they last across restarts and go with every request.
"""
import json
import os
import re
import threading
import time

import requests

import songpool

FILE = "feedback.jsonl"
DEFAULTS = {"groq": "llama-3.3-70b-versatile", "gemini": "gemini-2.5-flash", "anthropic": "claude-haiku-5-5"}
SYSTEM = (
    "You are the selector for Bizzfy TV's AI DJ, playing for a home in Kenya. The DJ engine handles beatmatching; you "
    "choose which of the candidate songs plays next. Every candidate already fits the tempo rule and the set's genre. "
    "Choose for flow: keep the groove and mood moving smoothly (similar drum feel and busyness, energy stepping gently "
    "along the arc), keep era and style together, avoid repeating an artist, and follow the listener's notes above "
    "everything else. Answer only JSON: {\"pick\": <candidate number>, \"why\": \"<one short sentence>\"}."
)

notes = []
lock = threading.Lock()
state = {"loaded": False, "error": "", "asked": 0, "answered": 0}


def keys():
    """(provider, key) for each key set, in the order they're tried."""
    out = [(p, os.environ.get(p.upper() + "_KEY", "").strip()) for p in ("groq", "gemini", "anthropic")]
    return [(p, k) for p, k in out if k]


def configured():
    return bool(keys())


def provider():
    return ",".join(p for p, _ in keys())


chosen = {}                 # provider -> model found on its list


def model(p=None):
    p = p or (keys()[0][0] if keys() else "")
    return os.environ.get(p.upper() + "_MODEL", "").strip() or chosen.get(p) or DEFAULTS.get(p, "")


def find_model(p, key):
    """A current model from the provider's own list (names change: the defaults went out of date within months)."""
    try:
        if p == "groq":
            ids = [m["id"] for m in requests.get("https://api.groq.com/openai/v1/models", timeout=15,
                                                 headers={"Authorization": f"Bearer {key}"}).json().get("data", [])]
            ids = [i for i in ids if not re.search(r"whisper|guard|tts|embed|vision|audio", i)]
            prefer = [r"gpt-oss-120b", r"llama.*(70b|maverick|scout)", r"qwen", r"llama"]
        elif p == "gemini":
            ms = requests.get("https://generativelanguage.googleapis.com/v1beta/models", timeout=15,
                              headers={"x-goog-api-key": key}).json().get("models", [])
            ids = [m["name"].split("/")[-1] for m in ms if "generateContent" in m.get("supportedGenerationMethods", [])]
            ids = [i for i in ids if not re.search(r"embed|image|tts|audio|live|exp|preview", i)]
            ids.sort(key=lambda i: [int(x) for x in re.findall(r"\d+", i)[:2]] or [0], reverse=True)
            prefer = [r"flash(?!-lite)", r"flash", r"pro"]
        else:
            return None
        for pat in prefer:
            hit = next((i for i in ids if re.search(pat, i)), None)
            if hit:
                chosen[p] = hit
                return hit
    except Exception:
        pass
    return None


def ask(system, user):
    """One reply from the first provider that answers (text), or raises the last error."""
    errs = []
    for p, key in keys():
        try:
            return ask_one(p, key, system, user)
        except Exception as e:
            # a model gone from the list: find a current one and try once more
            if getattr(getattr(e, "response", None), "status_code", 0) == 404 and find_model(p, key):
                try:
                    return ask_one(p, key, system, user)
                except Exception as e2:
                    e = e2
            errs.append(f"{p}: {scrub(e)}")
    state["error"] = " | ".join(errs)[:300]
    raise RuntimeError(state["error"] or "no AI key")


def scrub(e):
    """An error's text with no key in it (a provider's error can quote the request), and its HTTP body when there is one."""
    text = str(e)
    body = getattr(getattr(e, "response", None), "text", "") or ""
    text = (text.split(" for url:")[0] + (" - " + body[:160] if body else ""))
    for _, k in keys():
        text = text.replace(k, "***")
    return re.sub(r"key=[^&\s]+", "key=***", text)[:200]


def ask_one(p, key, system, user):
    m = model(p)
    if p == "anthropic":
        r = requests.post("https://api.anthropic.com/v1/messages", timeout=25, headers={
            "x-api-key": key, "anthropic-version": "2023-06-01", "content-type": "application/json"},
            json={"model": m, "max_tokens": 300, "system": system, "messages": [{"role": "user", "content": user}]})
        r.raise_for_status()
        return "".join(b.get("text", "") for b in r.json().get("content", []))
    if p == "gemini":
        # the key in a header, never in the address (an error message quotes the address)
        r = requests.post(f"https://generativelanguage.googleapis.com/v1beta/models/{m}:generateContent",
                          headers={"x-goog-api-key": key}, timeout=25, json={
                              "systemInstruction": {"parts": [{"text": system}]},
                              "contents": [{"role": "user", "parts": [{"text": user}]}],
                              "generationConfig": {"responseMimeType": "application/json", "temperature": 0.7}})
        r.raise_for_status()
        return r.json()["candidates"][0]["content"]["parts"][0]["text"]
    # groq (and anything speaking the OpenAI chat format)
    base = os.environ.get("AI_URL", "https://api.groq.com/openai/v1")
    r = requests.post(f"{base}/chat/completions", timeout=25, headers={"Authorization": f"Bearer {key}"}, json={
        "model": m, "temperature": 0.7, "response_format": {"type": "json_object"},
        "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}]})
    r.raise_for_status()
    return r.json()["choices"][0]["message"]["content"]


def choose(payload):
    """payload: {"now": song, "candidates": [song...], "recent": [titles], "genre": ..., "time": ...} -> {"pick", "why"}."""
    if not configured():
        return {"error": "no AI key on the Space"}
    cands = payload.get("candidates") or []
    if len(cands) < 2:
        return {"error": "nothing to choose between"}
    with lock:
        recent_notes = notes[-25:]
    lines = [f"Set genre: {payload.get('genre', '?')}. Local time: {payload.get('time', '?')}.",
             f"Playing now: {json.dumps(payload.get('now', {}), ensure_ascii=False)}",
             f"Played recently (oldest first): {json.dumps(payload.get('recent', []), ensure_ascii=False)}"]
    if recent_notes:
        lines.append("The listener's notes, newest last (follow them):")
        lines += [f"- {n['text']}" + (f" (during: {n['context']})" if n.get("context") else "") for n in recent_notes]
    lines.append("Candidates:")
    lines += [f"{i}. {json.dumps(c, ensure_ascii=False)}" for i, c in enumerate(cands)]
    state["asked"] += 1
    try:
        text = ask(SYSTEM, "\n".join(lines))
        m = re.search(r"\{.*\}", text, re.S)
        out = json.loads(m.group(0) if m else text)
        pick = int(out.get("pick"))
        if not 0 <= pick < len(cands):
            return {"error": f"pick {pick} out of range"}
        state["answered"] += 1
        state["error"] = ""
        return {"pick": pick, "why": str(out.get("why", ""))[:200]}
    except Exception as e:
        return {"error": scrub(e)}


def load(token):
    from huggingface_hub import hf_hub_download
    try:
        path = hf_hub_download(songpool.REPO, FILE, repo_type="dataset", token=token, force_download=True)
        with open(path, encoding="utf-8") as f:
            with lock:
                notes[:] = [json.loads(l) for l in f if l.strip()]
    except Exception:
        pass
    state["loaded"] = True


def genre_asked(text, genres):
    """The genre a note asks the set to switch to (one of the TV's own menu names), or "" when it doesn't."""
    if not configured() or not genres:
        return ""
    try:
        out = ask("A listener of a DJ set wrote a note. If it asks to change the music to a different genre or style, "
                  "answer with that genre's exact name from this list; otherwise an empty string. Answer only JSON: "
                  "{\"genre\": \"<name or empty>\"}.\nGenres: " + json.dumps(genres, ensure_ascii=False),
                  "Note: " + text)
        m = re.search(r"\{.*\}", out, re.S)
        g = str(json.loads(m.group(0) if m else out).get("genre", "")).strip()
        return g if g in genres else ""
    except Exception:
        return ""


def add_note(text, context, token, genres=None):
    """A note from the listener: a request to change genre is answered as one (and not kept); the rest is kept for
    every pick from now on."""
    text = (text or "").strip()[:300]
    if not text:
        return {"error": "empty note"}
    g = genre_asked(text, genres or [])
    if g:
        return {"ok": True, "genre": g}
    with lock:
        notes.append({"text": text, "context": (context or "")[:200], "at": int(time.time())})
        lines = [json.dumps(n, ensure_ascii=False) for n in notes[-200:]]
    if token:
        from huggingface_hub import upload_file
        path = "/tmp/" + FILE
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
        try:
            upload_file(path_or_fileobj=path, path_in_repo=FILE, repo_id=songpool.REPO, repo_type="dataset",
                        token=token, commit_message="a listener's note")
        except Exception as e:
            state["error"] = str(e)[:200]
    return {"ok": True, "notes": len(notes)}


def stats():
    with lock:
        n = len(notes)
    return {"on": configured(), "provider": provider() if configured() else "", "model": ",".join(model(p) for p, _ in keys()),
            "notes": n, "asked": state["asked"], "answered": state["answered"], "error": state["error"]}
