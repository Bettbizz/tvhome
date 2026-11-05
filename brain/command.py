"""
Voice / typed commands for the TV ("play some Nameless", "put on Lingala", "open YouTube", "turn it up"): the AI turns
what was said into one action the TV knows, with its details. The TV sends what it has (its apps, the DJ's genres,
whether a set plays) so names can be matched; the TV does the action (TvCommand.kt).
"""
import json
import re

import aidj

ACTIONS = """
play_song {"query": song and/or artist to search}      - play a particular song or artist (DJ set from it, or next if one plays)
play_genre {"genre": one of the genres listed}          - DJ set in a genre / style / mood that matches a listed genre
dj_stop {}                                              - stop the music / the DJ
dj_skip {}                                              - skip the next song the DJ picked
dj_mix_now {}                                           - go to the next song now
volume {"dir": "up" | "down", "steps": 1-10}            - louder / quieter (steps 2 if not said, 5 for "a lot")
mute {}                                                 - mute or unmute
open_app {"app": one of the apps listed}                - open an app
movie {"title": film or series title}                   - watch a film or series (opens it in MovieBox)
karaoke {"on": true | false}                            - karaoke on / off
record {"on": true | false}                             - record the mix (mixtape) on / off
input {"source": "hdmi1" | "hdmi2" | "av" | "tv"}       - switch the TV's input
tv_off {}                                               - turn the TV off / go to sleep
reply {}                                                - anything else: just answer in "reply"
"""

SYSTEM = (
    "You control a Kenyan family's smart TV. Turn the user's request (often spoken, maybe in English, Swahili or "
    "Sheng) into exactly ONE action from this list, with its details:\n" + ACTIONS +
    "\nMatch genres and apps only to the names given. Also give 'reply': a short friendly confirmation (under 12 words) "
    "of what you're doing, or the answer for 'reply'. Reply as JSON: "
    '{"action": "...", "args": {...}, "reply": "..."}'
)


def parse(text, context):
    user = f"Request: {text}\nGenres: {', '.join(context.get('genres', []))}\nApps: {', '.join(context.get('apps', []))}\n" \
           f"DJ playing: {'yes' if context.get('dj') else 'no'}"
    try:
        r = aidj.ask(SYSTEM, user)
        m = re.search(r"\{.*\}", r, re.S)
        o = json.loads(m.group(0)) if m else {}
    except Exception:
        return {"action": "reply", "args": {}, "reply": "Sorry, I couldn't reach the AI just now."}
    if not isinstance(o.get("args"), dict):
        o["args"] = {}
    o.setdefault("action", "reply")
    o.setdefault("reply", "")
    return o
