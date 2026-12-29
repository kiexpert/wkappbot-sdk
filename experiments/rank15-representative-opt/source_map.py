"""Shared fail-closed source mapping and optional, normalized host RSS telemetry."""
import sys

def resolve_source(row,mapping):
    if not isinstance(mapping,dict) or not mapping:raise ValueError('missing source map')
    values=[row.get(k) for k in ('src','origin','pcm_source') if row.get(k)]
    url=row.get('url') or ''
    if not isinstance(url,str) or any(not isinstance(x,str) for x in values):raise ValueError('non-string source provenance')
    exact=set(values)
    found=[]
    for key,val in mapping.items():
        if not isinstance(key,str) or not key or not isinstance(val,dict) or any(not isinstance(val.get(k),str) or not val[k] for k in ('source','domain')):
            raise ValueError('invalid source map entry')
        # Hash/origin identifiers are exact only; retain existing URL substring shorthands.
        is_hash=len(key)==64 and all(c in '0123456789abcdefABCDEF' for c in key)
        if key in exact or (not is_hash and url and key in url):found.append(val)
    if len(found)!=1:raise ValueError('source map unresolved or ambiguous')
    return found[0]

def peak_rss_kib():
    if not (sys.platform.startswith('linux') or sys.platform=='darwin'):return None
    try:
        import resource
        value=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    except (ImportError,AttributeError,OSError):return None
    return value/1024 if sys.platform=='darwin' else value
