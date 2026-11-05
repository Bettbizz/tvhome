"""
Bizzfy TV - AI DJ brain.

Song analysis for the TV's AI DJ, run off the TV (a free Hugging Face Space with the Gradio SDK, or any machine with
Python: python app.py) so the TV's processor only mixes. For each song it takes Deezer's free 30-second preview and measures, with librosa:
  bpm     beat tracking on the audio (not Deezer's estimate), folded to 75-150 BPM
  key     chroma (CQT) matched to the 24 major / minor key profiles, as a Camelot code ("8A" = A minor)
  energy  0..1 from loudness, onset rate, brightness, spectral flux and how little the loudness swings
and from Deezer / LRCLIB the genre, artist, popularity and the choruses (from time-synced lyrics).

It is a standard Gradio app (free Hugging Face Spaces run on ZeroGPU hardware, which only hosts Gradio apps; no GPU
is used). The TV calls its API function "analyze" through Gradio's HTTP API:
  POST /gradio_api/call/analyze   {"data": ["<API_KEY secret>", "<JSON list of {uri,title,artist,duration_ms}>"]}
  GET  /gradio_api/call/analyze/<event_id>   -> "event: complete" / data: ["<JSON {uri: {bpm,key,energy,genre,
       artist,rank,choruses:[[start_ms,end_ms]...]}}>"]
Results are cached in memory for the life of the Space; the TV keeps its own copy of everything it receives.

It also speaks the DJ's drops when the TV's ElevenLabs allowance is used up ("speak": key, text, Kokoro voice ->
{"mp3": base64}), with Kokoro, a free open voice model that runs on the Space's CPU.
"""
import os
import re
import threading
from concurrent.futures import ThreadPoolExecutor

import numpy as np
import requests
import json

import gradio as gr

import aidj
import beats
import facts
import morning
import command
import riddims
import songpool

API_KEY = os.environ.get("API_KEY", "")
UA = {"User-Agent": "BizzfyTV-DJ-brain/1.0 (personal TV launcher)"}
cache = {}
lock = threading.Lock()
pool = ThreadPoolExecutor(max_workers=2)


def get_json(url, **kw):
    r = requests.get(url, headers=UA, timeout=15, **kw)
    r.raise_for_status()
    return r.json()


# ---------------- Deezer ----------------

def deezer(title, artist):
    a = re.split(r", | & | feat", artist)[0]
    t = title.split(" - ")[0].split(" (")[0]
    hits = get_json("https://api.deezer.com/search", params={"q": f"{a} {t}", "limit": 1}).get("data", [])
    if not hits:
        return None
    h = hits[0]
    genre = 0
    try:
        if h.get("album", {}).get("id"):
            genre = get_json(f"https://api.deezer.com/album/{h['album']['id']}").get("genre_id", 0) or 0
    except Exception:
        pass
    return {"preview": h.get("preview"), "artist": h.get("artist", {}).get("id", 0), "rank": h.get("rank", 0),
            "genre": genre, "deezer_bpm": None}


# ---------------- audio ----------------

MAJOR = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88])
MINOR = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17])
CAMELOT_MAJOR = [8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1]
CAMELOT_MINOR = [5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10]


def fold(bpm):
    while bpm > 150:
        bpm /= 2
    while bpm < 75:
        bpm *= 2
    return bpm


def norm(v, lo, hi):
    return float(min(1.0, max(0.0, (v - lo) / (hi - lo))))


def drum_pattern(y, sr, beats, hop=512):
    """The groove as one bar: kick, snare and hat bands on 16 steps (48 numbers, each band's shape around 1), beats
    tracked on the same hop. Songs at one tempo can still have very different drums; DjMusic compares these."""
    import librosa
    if len(beats) < 16:
        return None
    S = np.abs(librosa.stft(y, n_fft=1024, hop_length=hop)) ** 2
    f = librosa.fft_frequencies(sr=sr, n_fft=1024)
    flux = []
    for lo, hi in ((20, 150), (200, 2500), (5000, 11000)):
        e = np.log1p(S[(f >= lo) & (f < hi)].sum(0) * 100)
        flux.append(np.maximum(0, np.diff(e, prepend=e[0])))
    flux = np.array(flux)
    steps = np.zeros((3, 16))
    n = np.zeros(16)
    for i in range(len(beats) - 1):
        a, b = beats[i], beats[i + 1]
        for s in range(4):
            t0 = a + (b - a) * s / 4
            t1 = a + (b - a) * (s + 1) / 4
            k = (i % 4) * 4 + s
            steps[:, k] += flux[:, int(t0):max(int(t0) + 1, int(t1))].max(1)
            n[k] += 1
    steps /= np.maximum(n, 1)
    pat = steps / (steps.mean(1, keepdims=True) + 1e-9)
    return [round(float(v), 2) for v in pat.flatten()]


def analyze_audio(url):
    import librosa
    import tempfile
    data = requests.get(url, headers=UA, timeout=20).content
    with tempfile.NamedTemporaryFile(suffix=".mp3") as f:
        f.write(data)
        f.flush()
        y, sr = librosa.load(f.name, sr=22050, mono=True)
    if len(y) < sr * 8:
        return None
    # tempo: beat tracking over the onset envelope, refined around the estimate
    onset = librosa.onset.onset_strength(y=y, sr=sr)
    tempo, beats = librosa.beat.beat_track(onset_envelope=onset, sr=sr, start_bpm=110, tightness=100)
    tempo = float(np.atleast_1d(tempo)[0])
    if len(beats) > 8:                                   # median inter-beat interval is steadier than the estimate
        ibi = np.median(np.diff(librosa.frames_to_time(beats, sr=sr)))
        if ibi > 0:
            tempo = 60.0 / ibi
    bpm = round(fold(tempo), 2)
    # key: CQT chroma, averaged, correlated with the 24 profiles
    chroma = librosa.feature.chroma_cqt(y=y, sr=sr).mean(axis=1)
    best, code = -2.0, None
    for tonic in range(12):
        for prof, minor in ((MAJOR, False), (MINOR, True)):
            c = np.corrcoef(np.roll(chroma, -tonic), prof)[0, 1]
            if c > best:
                best = c
                code = f"{CAMELOT_MINOR[tonic]}A" if minor else f"{CAMELOT_MAJOR[tonic]}B"
    key = code if best > 0.5 else None
    # energy
    rms = librosa.feature.rms(y=y)[0]
    body = np.sort(rms)[len(rms) // 5:]
    loud_db = 20 * np.log10(max(1e-6, float(body.mean())))
    peaks = librosa.onset.onset_detect(onset_envelope=onset, sr=sr)
    onset_rate = len(peaks) / (len(y) / sr)
    centroid = float(librosa.feature.spectral_centroid(y=y, sr=sr).mean())
    flux = float(onset.mean())
    swing_db = 20 * np.log10(max(1e-6, np.percentile(rms, 95)) / max(1e-6, np.percentile(rms, 10)))
    energy = (0.30 * norm(loud_db, -26, -8) + 0.25 * norm(onset_rate, 1.5, 6.0) + 0.20 * norm(centroid, 1200, 3500)
              + 0.10 * norm(flux, 0.8, 2.5) + 0.15 * (1 - norm(swing_db, 4, 16)))
    return {"bpm": bpm, "key": key, "energy": round(float(energy), 3), "drums": drum_pattern(y, sr, beats)}


# ---------------- choruses (LRCLIB synced lyrics) ----------------

def choruses(title, artist, duration_ms):
    a = re.split(r", | & | feat", artist)[0]
    t = title.split(" - ")[0].split(" (")[0]
    try:
        hits = get_json("https://lrclib.net/api/search", params={"artist_name": a, "track_name": t})
    except Exception:
        return []
    sec = duration_ms / 1000.0
    hits = [h for h in hits if h.get("syncedLyrics") and (duration_ms <= 0 or abs((h.get("duration") or 0) - sec) <= 3)]
    if not hits:
        return []
    hit = min(hits, key=lambda h: abs((h.get("duration") or 0) - sec))
    lines = []
    for l in hit["syncedLyrics"].splitlines():
        m = re.match(r"\[(\d+):(\d+(?:\.\d+)?)\](.*)", l)
        if m:
            txt = re.sub(r"[^a-z0-9 ]", "", m.group(3).lower()).strip()
            if txt:
                lines.append((int((int(m.group(1)) * 60 + float(m.group(2))) * 1000), txt))
    n = len(lines)
    txt = [x[1] for x in lines]

    def end(p, k):
        return lines[p + k][0] if p + k < n else lines[p + k - 1][0] + 4000

    best = None
    for i in range(n - 1):
        for k in range(2, 13):
            if i + k > n:
                break
            pat = txt[i:i + k]
            occ, last = [], -99
            for p in range(n - k + 1):
                if p >= last + k and txt[p:p + k] == pat:
                    occ.append(p)
                    last = p
            if len(occ) < 2:
                continue
            d = end(i, k) - lines[i][0]
            if not (8000 <= d <= 45000):
                continue
            score = len(occ) * k
            if best is None or score > best[0] or (score == best[0] and k > best[2]):
                best = (score, occ, k)
    if not best:
        return []
    return [[lines[p][0], end(p, best[2])] for p in best[1]]


# ---------------- one song ----------------

def analyze_track(t):
    uri = t.get("uri", "")
    with lock:
        if uri in cache:
            return cache[uri]
    out = {"bpm": 0, "key": None, "energy": None, "genre": 0, "artist": 0, "rank": 0, "choruses": []}
    try:
        d = deezer(t.get("title", ""), t.get("artist", ""))
        if d:
            out.update(genre=d["genre"], artist=d["artist"], rank=d["rank"])
            if d.get("preview"):
                a = analyze_audio(d["preview"])
                if a:
                    out.update(a)
        out["choruses"] = choruses(t.get("title", ""), t.get("artist", ""), int(t.get("duration_ms") or 0))
    except Exception as e:
        out["error"] = str(e)[:200]
    with lock:
        cache[uri] = out
    return out


def pool_songs(key, query_json):
    """Gradio API function: songs from the pool, {"style", "lo", "hi", "limit"} -> JSON list."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    q = json.loads(query_json)
    return json.dumps(songpool.query(q.get("style", ""), q.get("lo", 0), q.get("hi", 0), min(int(q.get("limit", 200)), 500)))


def riddim_list(key, query_json):
    """Gradio API function: {"style", "lo", "hi", "limit"} -> riddims with their cuts; {"title", "artist"} -> a song's riddims."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    q = json.loads(query_json)
    if q.get("title"):
        return json.dumps(riddims.of_song(q["title"], q.get("artist", "")))
    if q.get("name"):
        return json.dumps(riddims.search(q["name"], min(int(q.get("limit", 20)), 50)))
    return json.dumps(riddims.query(q.get("style", ""), q.get("lo", 0), q.get("hi", 0), min(int(q.get("limit", 50)), 200)))


def analyze(key, tracks_json):
    """Gradio API function: analyse up to 20 songs; returns a JSON string {uri: result}."""
    songpool.busy_until[0] = __import__('time').time() + 60        # the walk gives way to the TV
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "wrong key"})
    try:
        tracks = json.loads(tracks_json)
    except Exception:
        return json.dumps({"error": "expected a JSON list of tracks"})
    if not isinstance(tracks, list):
        return json.dumps({"error": "expected a JSON list of tracks"})
    tracks = tracks[:20]
    results = list(pool.map(analyze_track, tracks))
    return json.dumps({t.get("uri", ""): r for t, r in zip(tracks, results)})


# ---------------- the DJ's voice (when ElevenLabs' free allowance is used up) ----------------

# Kokoro (82M parameters, Apache licence) runs on the Space's CPU. American voices start "a", British ones "b".
VOICES = {"am_michael", "am_adam", "am_fenrir", "af_heart", "bm_george", "bm_daniel", "bm_lewis", "bf_emma"}
WHISPER = "whisper"                                       # a woman's voice with the voicing taken out
tts_lock = threading.Lock()
pipelines = {}


def pipeline(lang):
    from kokoro import KPipeline
    if lang not in pipelines:
        # on the CPU: ZeroGPU hardware reports a GPU that only exists inside @spaces.GPU functions
        pipelines[lang] = KPipeline(lang_code=lang, repo_id="hexgrad/Kokoro-82M", device="cpu")
    return pipelines[lang]


def to_mp3(audio, sr):
    import io
    import subprocess
    import soundfile as sf
    buf = io.BytesIO()
    try:
        sf.write(buf, audio, sr, format="MP3")
        return buf.getvalue()
    except Exception:
        wav = io.BytesIO()
        sf.write(wav, audio, sr, format="WAV")
        return subprocess.run(["ffmpeg", "-loglevel", "error", "-f", "wav", "-i", "pipe:0", "-b:a", "128k", "-f", "mp3", "pipe:1"],
                              input=wav.getvalue(), capture_output=True, check=True).stdout


def whispered(audio, sr):
    """Speech as a whisper: the same words and shape in time, breath in place of the vocal cords (random phase)."""
    from scipy.signal import istft, stft
    f, _, z = stft(audio, sr, nperseg=512)
    rng = np.random.default_rng(7)
    z = np.abs(z) * np.exp(2j * np.pi * rng.random(z.shape)) * (f >= 250)[:, None]
    _, y = istft(z, sr, nperseg=512)
    y = y[:len(audio)]
    return (y / max(1e-6, np.max(np.abs(y))) * 0.85).astype(np.float32)


def speak(key, text, voice):
    """Gradio API function: one spoken line as MP3; returns a JSON string {"mp3": "<base64>"} or {"error": ...}."""
    import base64
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "wrong key"})
    text = (text or "").strip()[:300]
    if not text:
        return json.dumps({"error": "nothing to say"})
    whisper = voice == WHISPER
    voice = "af_nicole" if whisper else voice if voice in VOICES else "am_michael"
    try:
        with tts_lock:
            parts = [a for _, _, a in pipeline(voice[0])(text, voice=voice, speed=0.9 if whisper else 1.0)]
        audio = np.concatenate([p.numpy() if hasattr(p, "numpy") else np.asarray(p) for p in parts]).astype(np.float32)
        if whisper:
            audio = whispered(audio, 24000)
        return json.dumps({"mp3": base64.b64encode(to_mp3(audio, 24000)).decode()})
    except Exception as e:
        return json.dumps({"error": str(e)[:200]})


def health():
    return json.dumps({"ok": True, "cached": len(cache), "voice": True, "pool": songpool.stats(), "riddims": riddims.stats(),
                       "ai": aidj.stats()})


def ai_choose(key, payload_json):
    """Gradio API function: the AI DJ's pick among the TV's candidates (see aidj.py)."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    return json.dumps(aidj.choose(json.loads(payload_json)), ensure_ascii=False)


def ai_note(key, note_json):
    """Gradio API function: a listener's note ({"text", "context"}), kept for every pick from now on."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    n = json.loads(note_json)
    return json.dumps(aidj.add_note(n.get("text", ""), n.get("context", ""), os.environ.get("HF_TOKEN", ""),
                                    n.get("genres") or []))


def song_fact(key, song_json):
    """Gradio API function: {"title", "artist", "style"} -> {"line": one fact the DJ can say about it, or ""} (facts.py)."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    s = json.loads(song_json)
    return json.dumps({"line": facts.fact(s.get("title", ""), s.get("artist", ""), s.get("style", ""))}, ensure_ascii=False)


def morning_brief(key, opts_json):
    """Gradio API function: {"city", "name"} -> {"script": the morning brief to say, "weather", "headlines"} (morning.py)."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    o = json.loads(opts_json or "{}")
    return json.dumps(morning.brief(o.get("city") or "Nairobi", o.get("name") or ""), ensure_ascii=False)


def tv_command(key, cmd_json):
    """Gradio API function: {"text", "genres", "apps", "dj"} -> {"action", "args", "reply"} (command.py)."""
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    c = json.loads(cmd_json or "{}")
    return json.dumps(command.parse(c.get("text", "")[:300], c), ensure_ascii=False)


def beat_track(key, clip_json):
    """Gradio API function: {"sr", "pcm": base64 16-bit mono} -> the clip's bar one by Beat This! (see beats.py)."""
    import base64
    import time
    if not API_KEY or key != API_KEY:
        return json.dumps({"error": "bad key"})
    songpool.busy_until[0] = time.time() + 90           # the pool walk gives way: with it running answers took 16-19 s
    try:
        c = json.loads(clip_json)
        return json.dumps(beats.track(base64.b64decode(c["pcm"]), int(c.get("sr", 16000))))
    except Exception as e:
        return json.dumps({"error": str(e)[:200]})


# ZeroGPU hardware expects at least one GPU function to be declared; this one is never called (no GPU is needed)
try:
    import spaces

    @spaces.GPU
    def _unused_gpu():
        return None
except Exception:
    pass

with gr.Blocks(title="Bizzfy DJ brain") as demo:
    gr.Markdown("### Bizzfy DJ brain\n\nSong analysis for the Bizzfy TV AI DJ is running. The TV calls the `analyze` API.")
    k = gr.Textbox(visible=False)
    t = gr.Textbox(visible=False)
    out = gr.Textbox(visible=False)
    gr.Button("Analyze", visible=False).click(analyze, [k, t], out, api_name="analyze", concurrency_limit=2)
    gr.Button("Health", visible=False).click(health, [], out, api_name="health")
    gr.Button("Pool", visible=False).click(pool_songs, [k, t], out, api_name="pool")
    gr.Button("Riddims", visible=False).click(riddim_list, [k, t], out, api_name="riddims")
    gr.Button("Choose", visible=False).click(ai_choose, [k, t], out, api_name="choose", concurrency_limit=2)
    gr.Button("Note", visible=False).click(ai_note, [k, t], out, api_name="note")
    gr.Button("Fact", visible=False).click(song_fact, [k, t], out, api_name="fact", concurrency_limit=2)
    gr.Button("Morning", visible=False).click(morning_brief, [k, t], out, api_name="morning", concurrency_limit=1)
    gr.Button("Command", visible=False).click(tv_command, [k, t], out, api_name="command", concurrency_limit=2)
    gr.Button("Beats", visible=False).click(beat_track, [k, t], out, api_name="beats", concurrency_limit=1)
    v = gr.Textbox(visible=False)
    gr.Button("Speak", visible=False).click(speak, [k, t, v], out, api_name="speak", concurrency_limit=1)

songpool.start(analyze_audio)
riddims.start(os.environ.get("HF_TOKEN", ""))
threading.Thread(target=aidj.load, args=(os.environ.get("HF_TOKEN", ""),), daemon=True).start()

if __name__ == "__main__":
    demo.queue(default_concurrency_limit=2).launch()
