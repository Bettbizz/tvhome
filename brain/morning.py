"""
The morning brief the TV says when it wakes you: the day, the weather where you are (Open-Meteo, free, no key) and a
few of Kenya's top headlines (the public RSS feeds of Nation, Capital FM and KBC), put in a warm radio presenter's
words by the AI. Only what the feeds and the forecast say: the AI may not add news or numbers.
"""
import datetime
import json
import re
import xml.etree.ElementTree as ET

import requests

import aidj

UA = {"User-Agent": "BizzfyTV-DJ-brain/1.0 (personal TV launcher; morning brief)"}
FEEDS = ["https://nation.africa/kenya/rss.xml", "https://capitalfm.africa/news/feed/", "https://www.kbc.co.ke/feed/"]
WEATHER = {0: "clear skies", 1: "mostly clear", 2: "partly cloudy", 3: "overcast", 45: "fog", 48: "fog", 51: "light drizzle",
           53: "drizzle", 55: "heavy drizzle", 61: "light rain", 63: "rain", 65: "heavy rain", 80: "rain showers",
           81: "rain showers", 82: "heavy showers", 95: "thunderstorms", 96: "thunderstorms with hail", 99: "thunderstorms with hail"}


def place(city):
    try:
        r = requests.get("https://geocoding-api.open-meteo.com/v1/search", headers=UA, timeout=10,
                         params={"name": city or "Nairobi", "count": 1, "language": "en"}).json()
        p = (r.get("results") or [None])[0]
        if p:
            return p["latitude"], p["longitude"], p.get("timezone") or "Africa/Nairobi", p["name"]
    except Exception:
        pass
    return -1.2864, 36.8172, "Africa/Nairobi", "Nairobi"


def weather(city):
    lat, lon, tz, name = place(city)
    try:
        d = requests.get("https://api.open-meteo.com/v1/forecast", headers=UA, timeout=10, params={
            "latitude": lat, "longitude": lon, "timezone": tz, "forecast_days": 1,
            "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code"}).json()["daily"]
        return {"place": name, "high": round(d["temperature_2m_max"][0]), "low": round(d["temperature_2m_min"][0]),
                "rain_chance": d["precipitation_probability_max"][0], "sky": WEATHER.get(d["weather_code"][0], "mixed weather")}
    except Exception:
        return {"place": name}


def headlines():
    out = []
    for url in FEEDS:
        try:
            r = requests.get(url, headers=UA, timeout=10)
            root = ET.fromstring(r.content)
            got = 0
            for it in root.iter("item"):
                t = (it.findtext("title") or "").strip()
                t = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", t))
                if t and t not in out:
                    out.append(t); got += 1
                if got >= 4:                                 # a few from each paper
                    break
        except Exception:
            continue
    return out[:12]


SYSTEM = (
    "You are a warm, upbeat Kenyan morning radio presenter waking up a household. Write what you'll say: a good-morning "
    "greeting with the day and date, today's weather from the forecast given, then three of the headlines given (pick "
    "ones a family cares about; skip gruesome ones), said simply. About 70 words, short spoken sentences, end by "
    "saying the music is coming up. Use ONLY the forecast and headlines given: never add a fact, name or number. "
    'Reply as JSON: {"script": "..."}'
)


def brief(city="Nairobi", name=""):
    w = weather(city)
    heads = headlines()
    today = datetime.datetime.utcnow() + datetime.timedelta(hours=3)
    user = (f"Today is {today.strftime('%A %d %B')}." + (f" The listener's name is {name}." if name else "") +
            f"\nForecast: {json.dumps(w)}\nHeadlines:\n" + "\n".join(f"- {h}" for h in heads))
    try:
        r = aidj.ask(SYSTEM, user)
        m = re.search(r"\{.*\}", r, re.S)
        script = (json.loads(m.group(0)).get("script") if m else "") or ""
    except Exception:
        script = ""
    if not script:
        # without the AI: the facts plainly
        script = f"Good morning! It's {today.strftime('%A %d %B')}."
        if "high" in w:
            script += f" In {w['place']}, {w['sky']} today, a high of {w['high']} and a low of {w['low']} degrees."
        if heads:
            script += " In the news: " + ". ".join(heads[:3]) + "."
        script += " Now, some music to start your day."
    return {"script": script.strip(), "weather": w, "headlines": heads[:5]}
