#!/usr/bin/env bash
set -euo pipefail
usage(){ echo 'Usage: bash verify-chain.sh --run   # Exact pinned reconstruction, no default work'; }
case "${1:-}" in
  ''|--help|-h) usage; echo 'Help only; no database operations performed.'; exit 0 ;;
  --run) [[ $# == 1 ]] || { usage >&2; exit 2; } ;;
  *) usage >&2; exit 2 ;;
esac
check(){ printf '%s  %s\n' "$1" "$2" | sha256sum -c -; }
check f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc main_pool.sqlite
python import_public_candidates.py --base main_pool.sqlite --base-sha256 f8489ed38cfad129b6febc57d90662603c9aad75731281d637f139e953e3ecfc --output-copy pool117524.sqlite --manifest human-public/manifest.json 58d7174b56c295c8839047f6c6e558263066a1a796c80f391cf4c5fe85736f6b --manifest human-public/delta-10/manifest.json b2ad43560cb5ee75533599c6e09e4dd253b65bf5848a1b0da121fc84910b29cf --technical-receipt human-tech-diverse-v2-20261230/aligned-hints.json 544e314303b736656f3ff7aa75a1aa13dfec330aa0521020fcc415d21fe015f7 --technical-receipt human-tech-vocab-growth-20261230/candidates.json bfba099b25512a1630b031f7ff496e4e5f8a1f10118330bf6d10f8a1435cbbd1
check 9abfb0899cb275263c446e5b6f3b9106ee6c198d21e5f7906ff268d8b9463f6c pool117524.sqlite
python import_korean_word_candidates.py --base pool117524.sqlite --base-sha256 9abfb0899cb275263c446e5b6f3b9106ee6c198d21e5f7906ff268d8b9463f6c --output-copy pool117578.sqlite --receipt korean-tech-train-20261230/candidates.json --receipt-sha256 35b906835c5ab903d9aa92bd4598b102ef29292004361fab4866d546ed34ef44 --design korean-tech-train-20261230/design.json
check 503142a5803502159541f0a3b28142edf9decbbe3b8386774fbdd6cf01b247f2 pool117578.sqlite
python import_korean_word_candidates.py --base pool117578.sqlite --base-sha256 503142a5803502159541f0a3b28142edf9decbbe3b8386774fbdd6cf01b247f2 --output-copy pool117761.sqlite --receipt korean-tech-train-v2-20261230/candidates.json --receipt-sha256 5c9e1a7f5fc3f1ec0ff2ecb6cd0c08adf33c37fa305872b51378ff249a9aa249 --design korean-tech-train-v2-20261230/design.json
check d2ed09687afe74a2473f37915970041e5b53d7e02e50dcc7e02b7a0d55b89da3 pool117761.sqlite
python import_technical_rate3.py --base pool117761.sqlite --base-sha256 d2ed09687afe74a2473f37915970041e5b53d7e02e50dcc7e02b7a0d55b89da3 --output-copy pool117962.sqlite --receipt human-tech-rate3-20261230/candidates.json --receipt-sha256 7ba83528529a1705551709817c9bbc731e0c106abb2b789e03da8dc42c891d3e --attribution human-tech-rate3-20261230/attribution.json --attribution-sha256 6d46bf53dafa1146a320c2b2e3e9a81d091ad779a0078fcb1314909a1877017e --prior human-tech-diverse-v2-20261230/aligned-hints.json --growth human-tech-vocab-growth-20261230/candidates.json
check 7df7d29715c3967c1086612eae71e2f23fd42f4f7fe0c5bd3fccbec8c270a446 pool117962.sqlite
D=korean-lingua-coda-v1-20261230
python import_ko_isolated_candidates.py --base pool117962.sqlite --base-sha256 7df7d29715c3967c1086612eae71e2f23fd42f4f7fe0c5bd3fccbec8c270a446 --output-copy pool118006.sqlite --receipt "$D/candidates.json" --receipt-sha256 e933f3bd37b32f3eeed0f1e4abe51363be9e9919ba1451d93e674c927b1e26e8 --manifest "$D/source-manifest.json" --manifest-sha256 b6b0197876d3014bfc062e90b1d6d7ebea81eb8bb12034c1fd6e8694d6d79843 --correction "$D/provenance-correction.json" --correction-sha256 a68d2d83d07690c5687fd65f1294ad01ac9971c493956b9c6db982eb49d1607d --design "$D/design.json" --design-sha256 0548d3c19134baf3f0a0779d16b96119cbd3ea19914b2a2ed40daf0e41c7500c
check 0cee253bb8cbe713be53fd98b05e5584e6351335ce4f3e6b3c95207033216056 pool118006.sqlite
D=whisper-commons-v1-20261230
python import_whisper_candidates.py --base pool118006.sqlite --base-sha256 0cee253bb8cbe713be53fd98b05e5584e6351335ce4f3e6b3c95207033216056 --output-copy pool118010.sqlite --receipt "$D/candidates.json" --receipt-sha256 47c0b79ada7dbca875d89ddafc430391c958c3dfb2439e5ba165e1dd9bfe2a95 --source "$D/source.json" --source-sha256 61d1e7a38df6f969a1d4244bf013b8afd6200321ed99dfa909900dc687282644
check 0e216cb764f67a348fb1fb519578704e448e47fd8f36ff0c55adf6da20b19703 pool118010.sqlite
D=whisper-rate-source-20261230
python import_whisper_utterances.py --base pool118010.sqlite --base-sha256 0e216cb764f67a348fb1fb519578704e448e47fd8f36ff0c55adf6da20b19703 --output-copy pool118082.sqlite --receipt "$D/actual-receipt.json" --receipt-sha256 95eb736ce5c568d39cadbddeaee4b1ded6b146d401ca3451f8d6f4101aa3456a --source "$D/source-pins.json" --source-sha256 e47ce9b4d583bfdfd225cef5ec7b2004f83d09ae8ff9cd9985469a13fef4aa4f
check 22b2f439e891cf7dfb9499051d3804777a01692a7dba6a92bce42f4416c17cb4 pool118082.sqlite
