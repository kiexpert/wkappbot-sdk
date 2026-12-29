"""Build an isolated, opt-in first-interval experiment from exact pinned source.
Never edits the caller's checkout, packaged binary, or production source.
"""
import hashlib,pathlib,shutil,subprocess,sys
if len(sys.argv)==1:
    print('Usage: startup_warm_probe.py EXACT_WKHUSH_SOURCE FRESH_OUTPUT_DIR');sys.exit(0)
if len(sys.argv)!=3:raise SystemExit('expected source and fresh output directory')
src=pathlib.Path(sys.argv[1]).resolve(strict=True);dest=pathlib.Path(sys.argv[2]).resolve();header=src/'theta_pll_bezier.hpp'
if dest.exists() or src==dest or src in dest.parents:raise SystemExit('output must be fresh and outside input tree')
if hashlib.sha256(header.read_bytes()).hexdigest()!='f89356e984dbe6ec6dbd9e185f6505d3a3d83cdb65b1ca166fd76cf21cc53621':raise SystemExit('wrong source revision')
# Validate the exact replacement and write only into the isolated copy.
shutil.copytree(src,dest,ignore=shutil.ignore_patterns('.git','wkhush','*.so','*.exe','__pycache__'))
p=dest/'theta_pll_bezier.hpp';s=p.read_text();before='double r = t_ema_frames_ / 10.0;';after='double r = have_interval_ ? t_ema_frames_ / 10.0 : 0.75; // experimental unlocked warm-start only'
if s.count(before)!=1:raise SystemExit('unexpected source shape')
p.write_text(s.replace(before,after))
if hashlib.sha256(p.read_bytes()).hexdigest()!='7c57e3017466e5a4e0caa6e3a243f6ecda386d11fcfdfab603339facd192ebb8':raise SystemExit('unexpected experimental source digest')
subprocess.run(['g++','-O3','-std=c++20','-pthread','-ffp-contract=off','-Wall','-Wextra','-Wno-unused-parameter','-I.','-o','wkhush-startup','tools/wkhush_cli.cpp','wk_shorthand_capi.cpp','wk_shorthand_pipe.cpp'],cwd=dest,check=True)
print('Built only isolated experiment',dest/'wkhush-startup')
