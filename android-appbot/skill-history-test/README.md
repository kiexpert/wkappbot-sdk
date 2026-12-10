# Local skill recovery pilot

The stock Git host check validates two bare, app-private repositories written without an
external Git program. The Android debug lab can commit one selected skill after its JSON
has been entered locally. A backup is a portable JSON checkpoint of that skill's base and
edited fields, not an executable archive or raw Git metadata. New backups use the Android
folder picker and become new files rather than overwriting older good files. Restore uses
the file picker, previews the three-way merge, and requires Apply. A stale preview or a
same-field conflict cannot move HEAD. A full uninstall requires an exported checkpoint;
an in-place upgrade retains the private history.

The disposable emulator test does an actual uninstall/reinstall. It carries only the
synthetic checkpoint out of app-private storage to the test runner and back into the
fresh app to exercise the same parser and restore engine. This test does not claim to
exercise a real Documents provider or the picker interactions end to end. The lab is
debug only and does not change release UI, catalog edits, existing skills or any remote.
