import re,unicodedata
def words(s):
 return re.findall(r"[a-z0-9]+(?:'[a-z0-9]+)?",unicodedata.normalize('NFC',s).casefold().replace('’',"'"))
def seconds(s):
 v=s.split(':');return (float(v[0])*3600 if len(v)==3 else 0)+float(v[-2])*60+float(v[-1])
def reference(vtt,start,end):
 rows=[]
 for block in re.split(r'\r?\n\r?\n',vtt.strip()):
  lines=block.splitlines()
  if not lines or '-->' not in lines[0]:continue
  a,b=(seconds(x.strip().split()[0]) for x in lines[0].split('-->'))
  if a>=start-1e-6 and b<=end+1e-6:rows.append((a,b,' '.join(lines[1:])))
 assert rows and abs(rows[0][0]-start)<1e-6 and abs(rows[-1][1]-end)<1e-6
 return words(' '.join(r[2] for r in rows)),len(rows)
def align(a,b):
 # Each cell lexicographically minimizes edit count, then maximizes exact matches.
 # Stable tertiary tie preference for diagonal, then deletion, then insertion.
 p=[(j,0,0,0,j) for j in range(len(b)+1)]
 for i,x in enumerate(a,1):
  row=[(i,0,0,i,0)]
  for j,y in enumerate(b,1):
   d=p[j-1]; same=x==y
   diag=(d[0]+(not same),d[1]+same,d[2]+(not same),d[3],d[4])
   d=p[j];delete=(d[0]+1,d[1],d[2],d[3]+1,d[4])
   d=row[-1];insert=(d[0]+1,d[1],d[2],d[3],d[4]+1)
   row.append(min((diag,delete,insert),key=lambda z:(z[0],-z[1])))
  p=row
 e,m,s,d,i=p[-1];assert m+s+d==len(a) and m+s+i==len(b)
 return {'edits':e,'matching_reference_words':m,'substitutions':s,'deletions':d,'insertions':i}
def has_anchor(ws,anchor):
 p=words(anchor)
 return any(ws[i:i+len(p)]==p for i in range(len(ws)-len(p)+1))
