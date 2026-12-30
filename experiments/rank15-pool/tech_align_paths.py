"""Explicit local input paths and non-overwriting output for technical hint research."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def sha_file(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f,"sha256").hexdigest()


def verify_file(path, expected):
    require(path.is_file() and sha_file(path)==expected, "input digest mismatch: "+path.name)
    return path


RANK_CORE_SHA = "b3ce35dcbd20654a0f565dd4fd39e6be1e2e78ab4bd523cb834b3d343df63e0a"

def verify_rank_core(directory):
    return verify_file(directory/"rank15_core.py",RANK_CORE_SHA)

def options(needs_prior=False, default_rank_core_dir=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--run",action="store_true")
    p.add_argument("--input-dir",type=Path)
    p.add_argument("--rank-core-dir",type=Path,default=default_rank_core_dir)
    p.add_argument("--dependency-dir",type=Path)
    p.add_argument("--output",type=Path)
    if needs_prior:
        p.add_argument("--prior",type=Path)
    a=p.parse_args()
    if not a.run:
        p.print_help()
        return None
    if not (a.input_dir and a.rank_core_dir and a.output and
            (not needs_prior or a.prior)):
        p.error("--run requires input, rank core, new output and prior (when requested)")
    require(a.input_dir.is_dir() and (a.rank_core_dir/"rank15_core.py").is_file(),
            "explicit input and rank core directories required")
    if a.dependency_dir is not None:
        require(a.dependency_dir.is_dir(),"dependency directory unavailable")
    require(a.output.parent.is_dir() and not os.path.lexists(a.output),"new output path required")
    return a


def write_new(path, value):
    require(not os.path.lexists(path),"new output path required")
    # Stage only the derived receipt in a unique temp file beside its output.
    # A pre-existing output or lack of hard-link support fails closed.
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False,mode="w",encoding="utf-8") as f:
        temp=Path(f.name)
        try:
            json.dump(value,f,indent=2)
            f.write("\n")
        except BaseException:
            # cleanup after close below even on a write / serialization error
            f.close()
            temp.unlink(missing_ok=True)
            raise
    try:
        os.link(temp,path)
    finally:
        temp.unlink()
