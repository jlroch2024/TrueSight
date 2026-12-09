"""Measures relationship finding on 40-F annual information forms, as the app reads them, and saves Gemini's answers.

Run by hand from the repository root, with the backend compiled and jsoup on the class path:
    python docs/examples/measure_forty_f.py <folder of the filings' exhibit 99.1 files, named <ticker>.htm> <jsoup jar>
It extracts each form with ReportTextExtractor, chooses what is sent with ReportSection.forAi("40-F", ...), reads the
prompt from RelationshipFinder.java and the key from .env, and sends three forms to Gemini. Never from a test.
"""
import concurrent.futures
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
RESULT = ROOT / "docs" / "examples" / "forty-f-reading-judge.json"
JAVA = ROOT / "backend" / "src" / "main" / "java" / "com" / "truesight" / "relationship" / "RelationshipFinder.java"
FIELDS = ["company", "alsoKnownAs", "commonName", "ticker", "relationship", "provides", "quote", "criticality", "criticalityQuote"]
SCHEMA = {"type": "ARRAY", "items": {"type": "OBJECT", "properties": {k: {"type": "STRING"} for k in FIELDS},
                                     "required": FIELDS, "propertyOrdering": FIELDS}}

# Labelled by hand on 9 December 2026 from each form's text, before any Gemini call. "in": named in the text the app
# sends. "out": named only in paragraphs the app leaves out. Each link is a regular expression for the names the form
# uses, then ":S" for a supplier or ":C" for a customer, matched against "<company>:<S or C>" of each answer.
REPORTS = {
    # Magna International, 40-F filed 2026-03-27, exhibit 99.1:
    # https://www.sec.gov/Archives/edgar/data/749098/000119312526128771/d20215dex991.htm
    # Risk factor "Customer Concentration" and the sales table name its six largest customers.
    "MGA": {"name": "MAGNA INTERNATIONAL INC",
            "in": {"General Motors": "(general motors|^gm).*:C", "Mercedes-Benz": "mercedes.*:C", "Ford": "ford.*:C",
                   "BMW": "bmw.*:C", "Volkswagen": "volkswagen.*:C", "Stellantis": "stellantis.*:C"},
            "out": {}},
    # Cameco, 40-F filed 2026-03-19, exhibit 99.1:
    # https://www.sec.gov/Archives/edgar/data/1009001/000119312526116229/d34605dex991.htm
    # Cameco buys its share of JV Inkai's production; it supplies fuel bundles to Bruce Power; the Key Lake joint
    # venture mills Orano's share of McArthur River ore under a toll milling agreement.
    "CCJ": {"name": "CAMECO CORP",
            "in": {"JV Inkai": "inkai.*:S", "Bruce Power": "bruce.*:C"},
            "out": {"Orano": "orano.*:C"}},
    # Teck Resources, 40-F filed 2026-02-19, exhibit 99.1:
    # https://www.sec.gov/Archives/edgar/data/886986/000088698626000004/teck-20251231xexx991aif.htm
    # BC Hydro supplies power, Agrium Canada ammonia and AES Andes power; Teck delivers gold to Royal Gold and silver to
    # Franco-Nevada under streaming agreements.
    "TECK": {"name": "TECK RESOURCES LTD",
             "in": {"BC Hydro": "hydro.*:S", "Agrium Canada": "(agrium|nutrien).*:S", "AES Andes": "aes.*:S"},
             "out": {"Royal Gold": "royal gold.*:C", "Franco-Nevada": "(franco|fnh).*:C"}},
}


def template():
    block = re.search(r'PROMPT = """\n(.*?)""";', JAVA.read_text(encoding="utf-8"), re.S).group(1)
    return "\n".join(line[12:] for line in block.split("\n")).replace("\\\n", "")


def ask(prompt):
    env = dict(re.findall(r"^(GEMINI_API_KEY|GEMINI_MODEL)=(.+)$", (ROOT / ".env").read_text(encoding="utf-8"), re.M))
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{env['GEMINI_MODEL'].strip()}:generateContent"
    body = {"contents": [{"role": "user", "parts": [{"text": prompt}]}],
            "generationConfig": {"temperature": 0, "responseMimeType": "application/json", "responseSchema": SCHEMA}}
    for attempt in range(4):
        try:
            request = urllib.request.Request(url, json.dumps(body).encode(),
                                             {"Content-Type": "application/json", "x-goog-api-key": env["GEMINI_API_KEY"].strip()})
            with urllib.request.urlopen(request, timeout=300) as response:
                data = json.load(response)
            parts = data["candidates"][0]["content"]["parts"]
            return json.loads("".join(p.get("text", "") for p in parts if not p.get("thought"))), data.get("usageMetadata", {})
        except Exception:  # a slow or busy service: wait and try again
            if attempt == 3:
                raise
            time.sleep(8 * (attempt + 1))


def java(classpath, script, *args):
    subprocess.run(["java", "-cp", classpath, str(ROOT / "docs" / "examples" / script), *map(str, args)], check=True)


def main():
    folder, jsoup = pathlib.Path(sys.argv[1]), sys.argv[2]
    classes = str(ROOT / "backend" / "target" / "classes")
    prompt = template()

    def read(item):
        ticker, label = item
        with tempfile.TemporaryDirectory() as temp:
            text, out = pathlib.Path(temp) / "text.txt", pathlib.Path(temp) / "sent.txt"
            java(classes + ";" + jsoup if sys.platform == "win32" else classes + ":" + jsoup, "ExtractText.java",
                 folder / f"{ticker}.htm", text)
            java(classes, "SendSection.java", "40-F", text, out)
            sent = out.read_text(encoding="utf-8")
        answer, usage = ask(prompt.replace("%1$s", label["name"]).replace("%2$s", "40-F").replace("%3$s", sent))
        return ticker, len(sent), answer, usage

    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        results = list(pool.map(read, REPORTS.items()))

    saved, inside, outside = {}, [0, 0], [0, 0]
    tokens_in = tokens_out = 0
    for ticker, sent, answer, usage in results:
        names = "\n".join(f"{a['company']}:{a['relationship'][:1]}" for a in answer).lower().replace(":s", ":S").replace(":c", ":C")
        found = lambda rule: any(re.search(rule, line) for line in names.split("\n"))
        label = REPORTS[ticker]
        missed = [n for n, r in {**label["in"], **label["out"]}.items() if not found(r)]
        inside[0] += sum(found(r) for r in label["in"].values())
        inside[1] += len(label["in"])
        outside[0] += sum(found(r) for r in label["out"].values())
        outside[1] += len(label["out"])
        tokens_in += usage.get("promptTokenCount", 0)
        tokens_out += usage.get("candidatesTokenCount", 0) + usage.get("thoughtsTokenCount", 0)
        saved[ticker] = {"charactersSent": sent, "missed": missed, "answer": answer}
        print(f"{ticker}: sent {sent}, {len(answer)} links, missed {missed}: {', '.join(a['company'] for a in answer)}")
    print(f"labelled in the text sent {inside[0]} of {inside[1]}; outside it {outside[0]} of {outside[1]}")
    print(f"tokens per report: {tokens_in // len(results)} in, {tokens_out // len(results)} out and thinking")
    RESULT.write_text(json.dumps({"inTextSent": inside, "outsideTextSent": outside, "reports": saved}, indent=1, ensure_ascii=False) + "\n",
                      encoding="utf-8", newline="\n")


main()
