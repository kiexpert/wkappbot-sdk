"""Only eight exact reviewed Freesound player rows; not a general provider allowlist."""
import hashlib,json
SITES = (
    'https://freesound.org/people/OnlyTheGhosts/sounds/252653/',
    'https://freesound.org/people/bettsashl/sounds/131267/',
)
EXPECTED_ROW_SHA256S = frozenset((
    'f237e725a18d2e4c54f5493d46ac6d0cd75f7357ce08dd99ee4fe376f0f9937f',
    '1154220d7de91629eb89da2feceb06807747245aa2345d6333d1a048bb3635ec',
    '93b31fc7075cf1ca7c010c77a35c113b712ef46f1c380f31609666679953bdbe',
    '81f0b9f29c61150e1c3585b66a350bf6e3702988bb7419547afdc54698f8f474',
    'ee26cafa6081297e016564a02bbb64d1c4399300640b7e877237a3ec05f71180',
    'acdb3d8a6da6856b69bd14feb8c1181182c632123c0d192c076a2ba9673c10d4',
    'b1de7545330d32875c399237baa93f40e52db48aa8647084e2b7fa10b2b4a22e',
    'ee79977ae20f170bef0d71f713d4841ee09225277f67f7df7a9e6e8cecb50ec0',
))
def validate_preview(row):
    r={k:v for k,v in row.items() if k!='id'}
    if not isinstance(r.get('frames_blob'), bytes):
        return False
    r['frames_blob']=r['frames_blob'].hex()
    payload=json.dumps(r,sort_keys=True,ensure_ascii=False,separators=(',',':')).encode()
    return hashlib.sha256(payload).hexdigest() in EXPECTED_ROW_SHA256S
