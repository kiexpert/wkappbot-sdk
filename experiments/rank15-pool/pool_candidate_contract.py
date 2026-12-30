"""Review-only human candidate contract for the shared one-table pool."""
import hashlib
import json
import re
from urllib.parse import urlsplit

ORIGIN = 'HUMAN_PUBLIC_CANDIDATE_V1'
OPAQUE = re.compile(r'human:[0-9a-f]{64}\Z')
DIGEST = re.compile(r'[0-9a-f]{64}\Z')
MARKER = 'candidate-only'
UNMEASURED = 'noise:unmeasured'
REQUIRED_TAGS = {MARKER, UNMEASURED, 'human', 'no-lexical-join', 'no-auto-accept'}
LICENSE_URLS = {
    'CC BY-SA 4.0': 'https://creativecommons.org/licenses/by-sa/4.0/',
    'CC-BY-SA-4.0': 'https://creativecommons.org/licenses/by-sa/4.0/',
    'CC-BY-3.0': 'https://creativecommons.org/licenses/by/3.0/',
    'CC-BY-4.0': 'https://creativecommons.org/licenses/by/4.0/',
    'CC0': 'https://creativecommons.org/publicdomain/zero/1.0/',
    'CC0-1.0': 'https://creativecommons.org/publicdomain/zero/1.0/',
    'US-government-public-domain': 'https://www.fsi-language-courses.org/fsi-korean-basic-course-original/',
    'US-government-public-domain-original-not-2009-revision': 'https://www.fsi-language-courses.org/fsi-korean-basic-course-original/',
}


def validate_row(row):
    """Validate new candidate lane; do not reinterpret historic clean/noisy rows."""
    noise = row.get('noise')
    label = row.get('label', '')
    candidate = (noise == 'unknown' or row.get('origin') == ORIGIN
                 or isinstance(label, str) and label.startswith('human:'))
    if not candidate:
        if noise not in ('clean', 'noisy'):
            raise ValueError('unsupported noise value')
        return
    try:
        tags = json.loads(row['tags'])
        extra = json.loads(row['extra'])
        digest = extra['candidate_sha256']
        license_name = extra['license']
        source_url = urlsplit(extra['source_url'])
        valid = (
            noise == 'unknown' and row['origin'] == ORIGIN
            and row['source'] == 'human-public' and row['lang'] == 'ko'
            and row['mode'] == 'normal' and OPAQUE.fullmatch(label)
            and label == 'human:' + digest
            and row['codepoint'] is None and row['canonical_id'] is None
            and isinstance(tags, list) and all(isinstance(t, str) for t in tags)
            and len(tags) == 6
            and set(tags) == REQUIRED_TAGS | {'license:' + license_name}
            and license_name in LICENSE_URLS
            and extra['license_url'] == LICENSE_URLS[license_name]
            and source_url.scheme == 'https' and bool(source_url.hostname)
            and not (source_url.username or source_url.password or source_url.query or source_url.fragment)
            and DIGEST.fullmatch(extra['source_sha256'])
            and all(isinstance(extra[k], str) and extra[k].strip() for k in
                    ('attribution', 'modification', 'role', 'label_hint_provenance'))
            and extra['noise_condition'] in ('UNMEASURED', 'UNMEASURED_ANALOG_TAPE')
            and all(extra[k] is False for k in (
                'confirmed', 'auto_accept', 'lexical_join_eligible'))
            and type(extra['verified_hit_increment']) is int
            and extra['verified_hit_increment'] == 0
            and DIGEST.fullmatch(row['pcm_sha256'])
            and DIGEST.fullmatch(extra['source_provenance_manifest_sha256'])
            and re.fullmatch(r'[0-9a-f]{24}', extra['source_ref'])
        )
        if not valid:
            raise ValueError('unconfirmed human candidate contract')
        blob = row['frames_blob']
        count = row['code_count']
        if not (isinstance(blob, bytes) and type(count) is int and 0 < count <= 128
                and len(blob) == count * 2 and not any(blob[i] & 128 for i in range(1, len(blob), 2))
                and hashlib.sha256(blob).hexdigest() == row['frames_sha256']):
            raise ValueError('invalid packed codes')
        fields = ('lang', 'label', 'mode', 'noise', 'speed', 'stretch_kind',
                  'frames_sha256', 'origin', 'origin_row')
        if hashlib.sha256('\x1f'.join(str(row[k]) for k in fields).encode()).hexdigest() != row['sha256']:
            raise ValueError('invalid stable key')
    except (AssertionError, KeyError, TypeError, ValueError) as exc:
        raise ValueError('unconfirmed human candidate contract') from exc
