"""CI only. prepare: HiKE parquet -> raw clips + list.  score: decode outputs -> error rates and time table."""
import io, json, re, statistics, subprocess, sys, unicodedata

def prepare(parquet, out):
    import pyarrow.parquet as pq
    rows = pq.read_table(parquet).to_pylist()
    names = []
    for i, row in enumerate(rows):
        path = f"{out}/{i:04d}.raw"
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", "pipe:0", "-ar", "16000", "-ac", "1", "-f", "s16le", path],
                       input=row["audio"]["bytes"], check=True)
        names.append(path)
    open(f"{out}/list.txt", "w").write("\n".join(names) + "\n")
    json.dump([r["text_normalized"] for r in rows], open(f"{out}/refs.json", "w"), ensure_ascii=False)
    print("CLIPS", len(rows))

def chars(s):  # CER: letters and digits only, no spaces or punctuation
    return [c for c in unicodedata.normalize("NFC", s).lower() if c.isalnum()]

def mixed(s):  # Hangul syllables and English words / numbers
    return re.findall(r"[가-힣]|[a-z0-9']+", unicodedata.normalize("NFC", s).lower())

def edits(a, b):
    row = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        prev, row[0] = row[0], i
        for j, y in enumerate(b, 1):
            prev, row[j] = row[j], min(row[j] + 1, row[j - 1] + 1, prev + (x != y))
    return row[-1]

def score(work, outputs):
    refs = json.load(open(f"{work}/refs.json"))
    for name, path in outputs:
        hyp = {}
        for line in open(path, encoding="utf-8", errors="replace"):
            p, secs, audio, text = line.rstrip("\n").split("\t", 3)
            hyp[int(p.rsplit("/", 1)[1][:-4])] = (float(secs), float(audio), text)
        for label, ids in (("all", sorted(hyp)), ("rows0,20,91,92", [0, 20, 91, 92])):
            tot = {"cer": [0, 0], "mix": [0, 0]}
            for i in ids:
                for key, fn in (("cer", chars), ("mix", mixed)):
                    r = fn(refs[i]); tot[key][0] += edits(r, fn(hyp[i][2])); tot[key][1] += len(r)
            t = sorted(hyp[i][0] for i in ids)
            rtf = sum(hyp[i][0] for i in ids) / sum(hyp[i][1] for i in ids)
            slow = sum(hyp[i][0] > hyp[i][1] for i in ids)
            print(f"SCORE {name} {label} clips={len(ids)} CER={100*tot['cer'][0]/tot['cer'][1]:.2f}% "
                  f"mixed-token-error={100*tot['mix'][0]/tot['mix'][1]:.2f}% ({tot['mix'][0]}/{tot['mix'][1]}) "
                  f"s/clip median={statistics.median(t):.2f} p95={t[int(0.95*(len(t)-1))]:.2f} max={t[-1]:.2f} "
                  f"time/audio={rtf:.3f} slower-than-realtime={slow}")
        print(f"SCORE {name} clips-cut-at-18s={sum(1 for v in hyp.values() if v[1] >= 18.0)} "
              f"audio-mean={statistics.mean(v[1] for v in hyp.values()):.2f}s")

if __name__ == "__main__":
    if sys.argv[1] == "prepare":
        prepare(sys.argv[2], sys.argv[3])
    else:
        score(sys.argv[2], [a.split("=", 1) for a in sys.argv[3:]])
