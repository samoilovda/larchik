# /// script
# requires-python = ">=3.10"
# dependencies = ["wordfreq", "opencc-python-reimplemented"]
# ///
"""Makes names.models: how often each non-ASCII character turns up in a language.

Run: uv run --python 3.12 tools/make_models.py
A line is `language<TAB>encodings<TAB>cost:characters ...`, cost = -2 ln(probability), rounded.
Letters are lower case: the detector looks at capitals by itself.
Also makes names.tsv, the file names the detector is measured on.
Word frequencies: wordfreq by Robyn Speer (data CC BY-SA 4.0).
"""
import math, random
from collections import Counter, defaultdict
from opencc import OpenCC
from wordfreq import get_frequency_dict

LANGS = {
    "ru": "IBM866 windows-1251 KOI8-R", "uk": "IBM866 windows-1251",
    "de": "IBM850 windows-1252", "fr": "IBM850 windows-1252", "es": "IBM850 windows-1252",
    "pt": "IBM850 windows-1252", "it": "IBM850 windows-1252", "sv": "IBM850 windows-1252",
    "da": "IBM850 windows-1252", "fi": "IBM850 windows-1252",
    "pl": "IBM852 windows-1250", "cs": "IBM852 windows-1250", "hu": "IBM852 windows-1250",
    "tr": "IBM857 windows-1254", "el": "IBM737 windows-1253", "he": "IBM862 windows-1255",
    "ar": "windows-1256", "lt": "IBM775 windows-1257", "lv": "IBM775 windows-1257",
    "zh": "GB18030", "zh-Hant": "Big5", "ja": "windows-31j", "ko": "x-windows-949",
}
CJK = {"zh", "zh-Hant", "ja", "ko"}
to_hant = OpenCC("s2t").convert
random.seed(7)
model, sample = [], []
for lang, encodings in LANGS.items():
    base = "zh" if lang == "zh-Hant" else lang
    words = sorted(get_frequency_dict(base).items(), key=lambda x: -x[1])[:40000]
    if lang == "zh-Hant": words = [(to_hant(w), f) for w, f in words]
    counts = Counter()
    for w, f in words:
        # Flattened: names are made of nouns, not of the few words that fill a text.
        for c in w:
            if ord(c) >= 128 and c.isalpha():
                counts[c] += f ** 0.75
    # Texts drop the dots of "ё", people naming their files often do not.
    if lang == "ru": counts["ё"] = 0.006 * sum(counts.values())
    if lang == "tr": counts["İ"] = 0.03 * sum(counts.values())
    total = sum(counts.values())
    groups = defaultdict(str)
    for c, n in counts.most_common(2500 if lang in CJK else 120):
        cost = round(-2 * math.log(n / total))
        if cost <= 26: groups[cost] += c
    model.append(f"{lang}\t{encodings}\t" + " ".join(f"{k}:{v}" for k, v in sorted(groups.items())))
    # Names from words 200-30000 by rank, as people write them.
    pool = [w for w, _ in words[200:30000] if w.isalpha() and (lang in CJK or len(w) > 2)]
    pool = [w for w in pool if any(ord(c) >= 128 for c in w)] if lang not in CJK else [w for w in pool if all(ord(c) >= 128 for c in w) and len(w) > 1]
    encs = encodings.split()
    py = {"GB18030": "gbk", "Big5": "cp950", "windows-31j": "cp932", "x-windows-949": "cp949", "KOI8-R": "koi8-r"}
    pyenc = [py.get(e, e.lower().replace("ibm", "cp").replace("windows-", "cp")) for e in encs]
    made = 0
    while made < 300:
        ws = random.sample(pool, random.choice([1, 1, 2, 2, 3]))
        name = ("" if lang in CJK else " ").join(ws)
        style = random.random()
        name = name.capitalize() if style < .6 else name.upper() if style < .7 else name
        name = random.choice(["", "", "", "", "01 ", "2024-"]) + name + random.choice(["", " 2", " (1)", "_final"]) + random.choice([".txt", ".jpg", ".docx", ".mp3", "/1.pdf"])
        try: [name.encode(e) for e in pyenc]
        except UnicodeEncodeError: continue
        sample.append(f"{lang}\t{name}"); made += 1
open("app/src/main/resources/names.models", "w").write("\n".join(model) + "\n")
open("app/src/test/resources/names.tsv", "w").write("\n".join(sample) + "\n")
