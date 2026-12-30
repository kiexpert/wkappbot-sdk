"""Replay an exact committed public-audio receipt; explicit run only."""
from pathlib import Path
import sys
P = Path(__file__).resolve().parent
sys.path.insert(0,str(P.parent))
from verified_tech_audio import main

if __name__ == "__main__":
    main(P)
