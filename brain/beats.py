"""
Beats and downbeats of a clip of the song the TV is playing, by Beat This! (Foscarin, Schlueter and Widmer, ISMIR 2024;
CPJKU, MIT licence), on the Space's CPU. The TV's engine guesses "which beat is one" from where the bass hits most, which
a one-drop (kick on 3) can fool; this model was trained on downbeats across genres. The clip is not kept.
"""
import threading

import numpy as np

_lock = threading.Lock()
_model = None


def _get():
    global _model
    if _model is None:
        from beat_this.inference import Audio2Beats
        _model = Audio2Beats(checkpoint_path="final0", device="cpu", dbn=False)
    return _model


def track(pcm16, sr):
    """{"ref": a downbeat (s from the clip's start), "conf": how many downbeats agree with it, "beats_per_bar", "bpm"}."""
    y = np.frombuffer(pcm16, dtype="<i2").astype(np.float32) / 32768.0
    if len(y) < sr * 6:
        return {"error": "clip too short"}
    with _lock:
        beats, downbeats = _get()(y, sr)
    beats = np.asarray(beats, dtype=float)
    downbeats = np.asarray(downbeats, dtype=float)
    if len(beats) < 12 or len(downbeats) < 3:
        return {"error": "no clear beat", "beats": int(len(beats)), "downbeats": int(len(downbeats))}
    counts = [int(((beats >= a - 0.03) & (beats < b - 0.03)).sum()) for a, b in zip(downbeats[:-1], downbeats[1:])]
    bpb = int(np.median(counts))
    # each downbeat as a beat number; the bar's phase most of them share, and the last whole bar's downbeat on it
    idx = [int(np.argmin(np.abs(beats - d))) for d in downbeats]
    ph = [i % max(1, bpb) for i in idx]
    common = max(set(ph), key=ph.count)
    conf = ph.count(common) / len(ph)
    on = [i for i in idx if i % max(1, bpb) == common and i < len(beats) - 2]
    if not on:
        return {"error": "no whole bar"}
    if len(beats) >= 8:
        slope, icpt = np.polyfit(np.arange(len(beats)), beats, 1)
        ibi = float(slope)
        fit = icpt + slope * on[-1]
        ref = float(fit) if abs(fit - beats[on[-1]]) < 0.04 else float(beats[on[-1]])
    else:
        ibi = float(np.median(np.diff(beats)))
        ref = float(beats[on[-1]])
    return {"ref": round(ref, 4), "conf": round(float(conf), 2), "beats_per_bar": bpb,
            "bpm": round(60.0 / ibi, 2) if ibi > 0 else 0, "downbeats": int(len(downbeats)), "beats": int(len(beats))}
