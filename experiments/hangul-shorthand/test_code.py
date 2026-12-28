from hangul_code import *
import random,struct
r=random.Random(493)
def ascii_token(raw):return '=2.'+base64.urlsafe_b64encode(raw).decode().rstrip('=')
for i in range(1000):
    a=ascii_token(r.randbytes(32));h=ascii_to_hangul(a)
    assert len(h)==24 and hangul_to_ascii(h)==a and hangul_to_ascii(unicodedata.normalize('NFD',h))==a
for text in ['=1.'+'A'*43,'=2.'+'A'*42+'B','=2.'+'A'*44]:
    try:ascii_to_hangul(text)
    except ValueError:pass
    else:raise AssertionError('accepted malformed')
for i in range(11172):
    c=chr(BASE+i);j=spelling_jamo(c)
    assert not j['accepted'] and j['kind']=='SPELLING_CANDIDATE'
p=phoneme_notation(['k','a','ŋ','z','ʔ','ɐ','ɸ']);assert p['display']=='ㄱ·ㅏ·ㆁ·ㅿ·ㆆ·ㆍ·⟨ɸ⟩' and not p['accepted']
print('1000 256-bit NFC/NFD roundtrips, 11172 writing decompositions, archaic notation PASS')
print('example',ascii_to_hangul(ascii_token(bytes(32))),p['display'])
