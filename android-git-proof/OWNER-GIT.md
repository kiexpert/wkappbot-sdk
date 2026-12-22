# Official Android owner Git slice

Opt-in only, in the existing release package. No new package or port; no new bridge identity,
authentication route, device credential or Android OS permission. Use the owner-enrolled GitHub repository and explicit branch name via the existing login and harness.
Persist only a fine-grained token in Android Keystore-backed storage. Do not paste it into a
message, terminal or repository. The already-paired fixed Device Bridge OAuth session is required
for mutations, independently of app enrollment and the existing command harness.

Typed argv after `wkappbot`:
- `["git","branch-create","feature/my-change"]`
- `["git","file-write","proof.txt","initial"]`
- `["git","file-edit","proof.txt","initial","updated"]`
- `["git","commit","proof.txt","One fixture edit"]`
- `["git","push","feature/my-change"]`

Only the selected regular text file within the repository can be committed. Relative source paths are supported; traversal, Git metadata and symlink paths are not. Push uses the selected exact
`refs/heads/<branch>`, no force, no deletion, no redirects and no remote from MCP.
The existing harness checks the resolved push branch and GitHub applies its repository permissions
and branch protections. An older enrollment initially retains its original branch; selecting
another branch does not rename or overwrite the old checkout.

## Reproduce locally before signing

1. Build both native ABIs using `bash android-git-proof/build-owner-android.sh ABSOLUTE_NDK ABSOLUTE_OUT`.
   Pinned libgit2 1.9.7 and mbedTLS 3.6.8 archives are hash checked by their build scripts.
2. Host QA (OpenSSL backend; validates behavior rather than Android transport parity):
   `cmake -S android-git-proof -B out/host -DWK_GIT_NATIVE_HTTPS=ON -DCMAKE_BUILD_TYPE=Release`;
   `cmake --build out/host --target wk_git_owner -j 4`.
   Link `cc -shared -o out/host/owner-qa.so -Wl,--whole-archive out/host/libwk_git_owner.a -Wl,--no-whole-archive out/host/_deps/libgit2-build/libgit2.a -lssl -lcrypto -lpthread`.
   Generate a temporary localhost certificate/key with IP SAN 127.0.0.1. Run
   `python3 android-git-proof/owner-host-qa.py out/host/owner-qa.so android-git-proof/owner-host-fixture.py CERT KEY`.
   This creates a synthetic local server only; positive and negative safety checks include the exact
   commit blob/remote ref and protected main unchanged.
3. Build `android-appbot` with the official versionCode and `gradle :app:assembleRelease --no-daemon -PwkOwnerGitRelease=true -PwkOwnerGitReleaseLibDir=ABSOLUTE_OUT`.
   An unsigned local build is for inspection only. Official signing requires the established release
   keystore in the existing protected pipeline. Verify package equals the installed package,
   signer exactly matches, is not debuggable, and versionCode is higher than both current official
   and installed version codes. For a private signed artifact, publication is separate.
4. On an authorized disposable test installation, verify actual owner OAuth and enroll only its
   isolated repository; execute all five verbs via AppBot MCP and independently compare the
   resulting remote commit, blob and unchanged protected ref. Confirm a legacy raw bearer, wrong
   repo/branch/path and revoked enrollment cannot write. The release JNI contains **no** localhost
   fixture or test credential. Never treat native host QA alone as an Android or signed-upgrade pass.

### Independent dictation archive source proof

The dictation records screen's explicit local-save confirmation proposes a
separate bare repository under the app's noBackupFilesDir, never an enrolled
owner checkout. No credential, URL, push or working-tree path enters its JNI
operation. The repository contains only two blob paths per full text snapshot;
unchanged trees do not create duplicate commits. The review candidate is an
exact original→explicit owner-correction repeated in at least two distinct
sessions, with all conflicting alternatives withheld. No recognition model
reads or trains on it yet. The snapshot fails closed rather than truncating at
16 MiB per file. Prior Git commits retain previous text even after SQLite
changes; removing app data removes this private archive. No audio is stored.

Host synthetic proof (does not require the device): build
`dictation_local_archive.c` as a shared object against libgit2 headers and
library, then `python dictation-local-archive-host-test.py /path/to/library.so`.
The current direct release's owner-Git JNI library build is extended with the
separate local operation; a build not containing that native library reports
unavailable even if the archive DB exists. The new Kotlin/Compose/JNI wiring is
source proof only until Android compilation and a device/emulator test confirm
it. Do not claim physical archive save, Android deployment, recognition
improvement, or an owner enrollment change from the host test.
