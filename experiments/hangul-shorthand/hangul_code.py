"""Review-only Hangul rendering; raw fingerprints and phoneme evidence stay distinct."""
import base64,unicodedata,re
RAW_PREFIX='=한2.'
ASCII_PREFIX='=2.'
BASE=0xAC00
# Exactly 20 base-8192 digits = 260 bits, four trailing zero padding bits.
def ascii_to_hangul(token):
    if not re.fullmatch(r'=2\.[A-Za-z0-9_-]{43}',token):raise ValueError('invalid ASCII v2 token')
    raw=base64.b64decode(token[3:]+'=',altchars=b'-_',validate=True)
    if len(raw)!=32 or ASCII_PREFIX+base64.urlsafe_b64encode(raw).decode().rstrip('=')!=token:raise ValueError('noncanonical v2 token')
    x=int.from_bytes(raw,'big')<<4
    return RAW_PREFIX+''.join(chr(BASE+((x>>i)&8191)) for i in range(247,-1,-13))
def hangul_to_ascii(token):
    token=unicodedata.normalize('NFC',token)
    if not token.startswith(RAW_PREFIX):raise ValueError('wrong Hangul token version')
    tail=token[len(RAW_PREFIX):]
    if len(tail)!=20 or any(not BASE<=ord(c)<BASE+8192 for c in tail):raise ValueError('invalid Hangul token')
    x=0
    for c in tail:x=(x<<13)|(ord(c)-BASE)
    if x&15:raise ValueError('noncanonical padding')
    return ASCII_PREFIX+base64.urlsafe_b64encode((x>>4).to_bytes(32,'big')).decode().rstrip('=')
# Ordered MODERN Hangul writing components. This is spelling, not measured pronunciation.
L='ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ'
V='ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ'
T=('',*'ㄱㄲㄳㄴㄵㄶㄷㄹㄺㄻㄼㄽㄾㄿㅀㅁㅂㅄㅅㅆㅇㅈㅊㅋㅌㅍㅎ')
def spelling_jamo(text):
    out=[]
    for char in unicodedata.normalize('NFC',text):
        v=ord(char)-BASE
        if 0<=v<11172:out.append('·'.join(filter(None,(L[v//588],V[(v//28)%21],T[v%28]))))
        else:out.append(char)
    return {'kind':'SPELLING_CANDIDATE','accepted':False,'display':' '.join(out)}
# An explicit project notation from ALREADY supplied phoneme evidence.
# Historical values are not claimed; archaic signs are adopted as labelled mnemonics.
PHONEME={'k':'ㄱ','ɡ':'ㄱ','g':'ㄱ','kʰ':'ㅋ','k͈':'ㄲ','n':'ㄴ','t':'ㄷ','d':'ㄷ','tʰ':'ㅌ','t͈':'ㄸ','ɾ':'ㄹ','l':'ㄹ','m':'ㅁ','p':'ㅂ','b':'ㅂ','pʰ':'ㅍ','p͈':'ㅃ','s':'ㅅ','s͈':'ㅆ','tɕ':'ㅈ','dʑ':'ㅈ','tɕʰ':'ㅊ','tɕ͈':'ㅉ','h':'ㅎ','a':'ㅏ','ɛ':'ㅐ','ʌ':'ㅓ','e':'ㅔ','o':'ㅗ','u':'ㅜ','ɯ':'ㅡ','i':'ㅣ','ŋ':'ㆁ','z':'ㅿ','ʔ':'ㆆ','ɐ':'ㆍ'}
OLD={'ŋ':'옛이응','z':'반치음','ʔ':'여린히읗','ɐ':'아래아'}
def phoneme_notation(segments):
    # A caller must already supply symbols from a phoneme recognizer or verified alignment.
    # No waveform-to-phoneme inference is performed here; unknown symbols preserved.
    if not isinstance(segments,(list,tuple)) or any(not isinstance(x,str) or not x or len(x)>16 for x in segments):raise ValueError('invalid phoneme segments')
    return {'kind':'PHONEME_NOTATION','accepted':False,
            'display':'·'.join(PHONEME.get(x,'⟨'+x+'⟩') for x in segments),
            'archaic_annotated':[{ 'ipa':x,'glyph':PHONEME[x],'name':OLD[x],'note':'project notation, not a claim of exact historical sound'} for x in segments if x in OLD]}
