#!/usr/bin/env python3
"""Validate and package the WKAppBot portable plugin without secrets."""
import json
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parent
PACKAGE = ROOT / "package"
OUTPUT = ROOT / "dist" / "wkappbot-plugin.zip"
EXPECTED = "https://wkappbot-mcp.kiexpert.workers.dev/mcp"
manifest = json.loads((PACKAGE / "plugin.json").read_text(encoding="utf-8"))
config = json.loads((PACKAGE / "mcp.json").read_text(encoding="utf-8"))
assert manifest["$schema"] == "https://agent-plugins.org/schemas/1.0.0/plugin.schema.json"
assert manifest["name"] == "wkappbot"
assert manifest["extensions"]["com.openai"]["interface"]["displayName"] == "WKAppBot"
assert "apps" not in manifest["extensions"]["com.openai"]
assert "hooks" not in manifest["extensions"]["com.openai"]
assert len(config["mcpServers"]) == 1
server = config["mcpServers"]["wkappbot"]
assert server["type"] == "streamable-http"
assert server["url"] == EXPECTED
auth = server["extensions"]["com.openai"]["auth"]
assert auth["type"] == "oauth" and auth["client"]["mode"] == "dcr"
assert auth["resource"] == EXPECTED
assert "clientSecret" not in json.dumps(config)
skill_path = PACKAGE / "skills" / "connect-android" / "SKILL.md"
assert skill_path.read_text(encoding="utf-8").startswith("---\n")
allowed = {Path("plugin.json"), Path("mcp.json"), Path("skills/connect-android/SKILL.md")}
actual = {p.relative_to(PACKAGE) for p in PACKAGE.rglob("*") if p.is_file()}
assert actual == allowed, f"Unexpected package files: {actual ^ allowed}"
OUTPUT.parent.mkdir(parents=True, exist_ok=True)
with ZipFile(OUTPUT, "w", compression=ZIP_DEFLATED) as archive:
    for relative in sorted(actual):
        archive.write(PACKAGE / relative, relative.as_posix())
with ZipFile(OUTPUT) as archive:
    assert set(archive.namelist()) == {p.as_posix() for p in allowed}
    for filename in ("plugin.json", "mcp.json"):
        json.loads(archive.read(filename))
print(f"PASS portable plugin package: {OUTPUT}, files={len(allowed)}")
print("NOTE: package validation does not prove live phone pairing or OpenAI approval")
