# Official Android owner Git slice

Opt-in only, in the existing release package. No new package or port; no new bridge identity,
authentication route, device credential or Android OS permission. The owner enrolls a separate
pre-initialized GitHub test repository and one branch slug in the non-exported Settings screen.
Persist only a fine-grained token in Android Keystore-backed storage. Do not paste it into a
message, terminal or repository. The already-paired fixed Device Bridge OAuth session is required
for mutations, independently of app enrollment and the existing command harness.

Typed argv after `wkappbot`:
- `["git","branch-create"]`
- `["git","file-write","proof.txt","initial"]`
- `["git","file-edit","proof.txt","initial","updated"]`
- `["git","commit","proof.txt","One fixture edit"]`
- `["git","push"]`

Only the selected top-level Markdown/text file can be committed. Push has one fixed matching
`refs/heads/appbot-test/<slug>` refspec, no force, no deletion, no redirects and no remote from MCP.
The owner can revoke enrollment in Settings. No public Git coverage beyond these verbs is claimed.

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
