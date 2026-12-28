"""Compile fake-state fixture against pinned public MIT API headers. No inference."""
import argparse, hashlib, pathlib, subprocess, tempfile, urllib.request

PIN = "96ec4d9823e9d0211944172da35f9f29134af990"
HEADERS = {
    "include/whisper.h": "a7d19f7feb5be52426628ff07e0602de28a30dc4312d0d0603e1e536753f76dd",
    "ggml/include/ggml.h": "bdb0e75be8eeb1fc14a742015025505f5810d8200cbb40bda7e981101413440b",
    "ggml/include/ggml-cpu.h": "316279e004cdeb8e6ef78599acb602bf79a8abdf897fed9fd1914808c1518c6e",
    "ggml/include/ggml-backend.h": "34464da4b46314c710cd634626578c6f2a6811431d41eddaf5e8aa77082fea2a",
    "ggml/include/ggml-alloc.h": "d114067f9099c4a0e2bbc0625c676d4894d9cf0ea27168ee072c7de0e71bb51d",
}

def main():
    p=argparse.ArgumentParser()
    g=p.add_mutually_exclusive_group(required=True)
    g.add_argument("--headers", type=pathlib.Path)
    g.add_argument("--fetch-headers", action="store_true")
    args=p.parse_args()
    fixture=pathlib.Path(__file__).with_name("estimated_token_intervals_fixture.cpp")
    with tempfile.TemporaryDirectory() as temp:
        temp=pathlib.Path(temp)
        headers=temp/"headers"
        headers.mkdir()
        for rel, sha in HEADERS.items():
            name=pathlib.Path(rel).name
            if args.fetch_headers:
                url=f"https://raw.githubusercontent.com/ggml-org/whisper.cpp/{PIN}/{rel}"
                with urllib.request.urlopen(url,timeout=20) as f:
                    data=f.read(1_000_001)
            else:
                data=(args.headers/name).read_bytes()
            if len(data)>1_000_000 or hashlib.sha256(data).hexdigest()!=sha:
                raise ValueError(f"pinned API header mismatch: {name}")
            (headers/name).write_bytes(data)
        exe=temp/"test"
        subprocess.run(["g++","-std=c++17","-Wall","-Wextra","-Werror","-fsanitize=undefined",
                        "-I",str(headers),str(fixture),"-o",str(exe)],check=True,timeout=60)
        subprocess.run([str(exe)],check=True,timeout=20)

if __name__=="__main__":main()
