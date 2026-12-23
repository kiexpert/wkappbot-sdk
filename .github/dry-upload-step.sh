set -e
rm -rf rel; mkdir rel
cp bin/wkappbot.exe rel/
if [ -f "wkappbot-$VER.zip" ]; then cp "wkappbot-$VER.zip" rel/; fi
names="$(cd rel && ls)"
(cd rel && sha256sum $names | sed 's/ \*/  /' > SHA256SUMS && cat SHA256SUMS)
KEEP_UNSUMMED=true bash .github/scripts/release-upload.sh "$TAG" rel $names
