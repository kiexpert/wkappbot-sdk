#!/usr/bin/env python3
"""Write one release number into CHANGELOG.md, README.md and VERSIONING.md together, so they cannot drift apart.
usage: release-docs.py 7.14.162     (the notes are written beforehand with the number as 7.14.N)
Nothing is written unless all three files can be: a missing placeholder or current-version line stops the run."""
import re, sys

def main(version):
    m = re.fullmatch(r'(\d+\.\d+)\.\d+', version)
    if not m: sys.exit('not a version: ' + version)
    mark = m.group(1) + '.N'
    text = {}
    for name in ('CHANGELOG.md', 'README.md', 'VERSIONING.md'):
        with open(name, encoding='utf-8', newline='') as f: text[name] = f.read()
    for name in ('CHANGELOG.md', 'README.md'):
        if mark not in text[name]: sys.exit('%s: no %s placeholder' % (name, mark))
        text[name] = text[name].replace(mark, version)
    text['VERSIONING.md'], n = re.subn(r'(## Current version\r?\n\r?\n`v)\d+\.\d+\.\d+(-sdk`)', r'\g<1>' + version + r'\g<2>', text['VERSIONING.md'])
    if n != 1: sys.exit('VERSIONING.md: no current-version line')
    for name, body in text.items():
        with open(name, 'w', encoding='utf-8', newline='') as f: f.write(body)
    print('CHANGELOG.md, README.md, VERSIONING.md -> ' + version)

if __name__ == '__main__':
    if len(sys.argv) != 2:
        print('usage: release-docs.py <version>  (nothing changed)'); sys.exit(0)
    main(sys.argv[1])
