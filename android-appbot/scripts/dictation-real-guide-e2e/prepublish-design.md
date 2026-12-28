# Proposed exact signed AppBot pre-publication gate (not applied)

Current signing is main-only: `check-release-secret` only runs against main, then `build-release-apk` produces `android-appbot-release-apk` after native and signer verification. PR builds do not expose signing keys. Never broaden secret availability to PRs.

To prevent publication until the same signed bytes pass actual Guide QA, separately review the release policy and make only the following narrow workflow wiring changes:

1. In the existing main-only `build-release-apk`, expose output identifiers for the existing upload step (give it id `qa_signed_artifact`): `artifact-id` and `artifact-digest` documented by actions/upload-artifact v4. Immediately before that step calculate exact APK SHA-256 of app/build/outputs/apk/release/app-release.apk in an id `qa_apk_identity` step using sha256sum and GITHUB_OUTPUT. Leave signing and native audit unchanged. The APK version is github.run_number, as currently stamped. The GitHub commit is github.sha. Normalize upload digest to exactly 64 lowercase hex (artifact metadata API is sha256:<hex>).
2. In the main-only Android build workflow add the following separate job:

```yaml
actual-signed-guide:
  needs: [build-release-apk]
  if: github.ref == 'refs/heads/main' && github.event_name != 'pull_request' && needs.build-release-apk.result == 'success'
  permissions:
    actions: read
    contents: read
  uses: ./.github/workflows/android-real-guide-mic-e2e.yml
  with:
    same_run: true
    artifact_id: ${{ needs.build-release-apk.outputs.qa_artifact_id }}
    build_run_id: ${{ format('{0}', github.run_id) }}
    artifact_zip_sha256: ${{ needs.build-release-apk.outputs.qa_zip_sha256 }}
    apk_sha256: ${{ needs.build-release-apk.outputs.qa_apk_sha256 }}
    source_commit: ${{ github.sha }}
    version_code: ${{ format('{0}', github.run_number) }}
```

3. Append `actual-signed-guide` to existing `release-apk.needs` and require `needs.actual-signed-guide.result == 'success'` in the existing fail-closed publication condition. Do not substitute a source-only check, debug fixture, historical r1469, mutable latest APK, or nonexact successful run. The QA job downloads the original exact artifact; publication downloads those same signed bytes. Publish should also verify the same APK digest before upload. No changes to the actual owner phone.
4. The current historical baseline fails strict recognition and this policy would therefore block publishing a similarly failing new build. Do not apply this gate to in-flight release or production policy without separate owner/reviewer direction. Keep research, candidate DB work, and ordinary PR CI parallel.

Expected added latency: earlier disposable AVD actual jobs took about 5–7 minutes wall for two Korean cases, plus a possible 12-minute native model preparation timeout and a 35-minute total job cap. This is actual data-path QA, not a physical Fold5/stereo proof. Same-run metadata may be read before the total signing workflow completes, but requires the successful exact signed APK job and the already uploaded exact artifact. An unavailable artifact, bad hash, failed model, wrong speech, or unavailable emulator is failure, never green.

Manual testing after signing but before publication is not guaranteed possible in the existing workflow because it automatically proceeds to release once its current needs pass. Reusable same-run gating is the correct prepublication design if adopted. No live publication modifications are included in this proposed document.
