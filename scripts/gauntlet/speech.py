#!/usr/bin/env python3
"""Speech test on the emulator with recorded clips and no model call: the recogniser hears each clip from a
file through the debug receiver's `listen` command. Prints the heard text, word errors against the reference
and the time from the end of the audio to the final text.
Usage: speech.py <clips dir with cNN.pcm and phrases.txt> <out.json> [--hints "A|B|C"] [--default] [--max N]"""
import json, os, re, subprocess, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run as r

def words(text):
    return re.sub(r"[^a-z0-9 ]", " ", text.lower()).split()

def errors(ref, hyp):
    """Word-level edit distance."""
    d = list(range(len(hyp) + 1))
    for i, a in enumerate(ref, 1):
        prev, d[0] = d[0], i
        for j, b in enumerate(hyp, 1):
            prev, d[j] = d[j], min(d[j] + 1, d[j - 1] + 1, prev + (a != b))
    return d[len(hyp)]

def main():
    clips, out = sys.argv[1], sys.argv[2]
    hints = sys.argv[sys.argv.index("--hints") + 1] if "--hints" in sys.argv else None
    best = sys.argv[sys.argv.index("--max") + 1] if "--max" in sys.argv else "1"
    refs = [l.strip() for l in open(os.path.join(clips, "phrases.txt")) if l.strip()]
    serial = ["adb", "-s", "emulator-5554"]
    results = []
    for n, ref in enumerate(refs, 1):
        name = f"c{n:02d}.pcm"
        size = os.path.getsize(os.path.join(clips, name))
        audio_ms = size * 1000 // 32000
        subprocess.run(serial + ["push", os.path.join(clips, name), "/data/local/tmp/" + name], check=True, capture_output=True)
        r.shell(f"run-as {r.APP} mkdir -p no_backup/gauntlet")
        r.shell(f"run-as {r.APP} cp /data/local/tmp/{name} no_backup/gauntlet/{name}")
        r.shell(f"run-as {r.APP} rm -f no_backup/gauntlet/sp{n}.heard")
        extra = f" --ei max {best}" + (" --ez ondevice false" if "--default" in sys.argv else "")
        if hints:
            extra += " --es hints " + json.dumps(hints)
        r.shell(f"am broadcast -n {r.RECEIVER} --es listen sp{n} --es audio {name}{extra}")
        heard = None
        for _ in range(60):
            time.sleep(0.5)
            text = r.shell(f"run-as {r.APP} cat no_backup/gauntlet/sp{n}.heard", check=False)
            try:
                heard = json.loads(text); break
            except ValueError:
                pass
        heard = heard or {"error": "no result in 30 s"}
        # This recogniser can end a file with an empty final list after giving the words as partial results.
        got = (heard.get("results") or [heard.get("last_partial", "")])
        e = errors(words(ref), words(got[0]))
        results.append({"n": n, "ref": ref, "heard": got, "word_errors": e, "ref_words": len(words(ref)), "audio_ms": audio_ms,
                        "after_audio_ms": heard.get("ms", 0) - audio_ms if "ms" in heard else None, "raw": heard})
        print(f"{n:2} err={e}/{len(words(ref))} after_audio={results[-1]['after_audio_ms']} | {ref} -> {got[0] if got else None} {heard.get('error', heard.get('failed', ''))}", flush=True)
    json.dump(results, open(out, "w"), indent=1)
    total = sum(x["ref_words"] for x in results); wrong = sum(x["word_errors"] for x in results)
    answered = [x for x in results if x["heard"][0]]
    print(f"finals that carried text: {sum(1 for x in results if x['raw'].get('results'))}/{len(results)}")
    after = sorted(x["after_audio_ms"] for x in answered if x["after_audio_ms"] is not None)
    print(f"clips answered {len(answered)}/{len(results)}; word errors {wrong}/{total}; exact {sum(1 for x in results if x['word_errors'] == 0)}/{len(results)}; "
          f"after-audio median {after[len(after)//2] if after else None} ms")

if __name__ == "__main__":
    main()
