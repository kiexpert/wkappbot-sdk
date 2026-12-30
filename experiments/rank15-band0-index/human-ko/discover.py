import json,re,urllib.parse,urllib.request,time
UA='Rank15 acoustic research audit/1.0; public CC0 pronunciation metadata'
def get(params):
 url='https://commons.wikimedia.org/w/api.php?'+urllib.parse.urlencode(dict(format='json',**params))
 with urllib.request.urlopen(urllib.request.Request(url,headers={'User-Agent':UA}),timeout=20) as r:return json.load(r)
def main():
    p=dict(action='query',list='categorymembers',cmtitle='Category:Lingua Libre pronunciation-kor',cmtype='file',cmlimit=500)
    items=[]
    while True:
     r=get(p);items+=r['query']['categorymembers']
     if 'continue' not in r:break
     p.update(r['continue']);time.sleep(.3)
    single=[dict(title=x['title'],pageid=x['pageid'],label=re.search(r'-([가-힣])\.wav$',x['title']).group(1)) for x in items if re.search(r'-([가-힣])\.wav$',x['title'])]
    print('category files',len(items),'single',len(single))
    for x in single:print(x['title'])
    open('single-meta.json','w').write(json.dumps(single,ensure_ascii=False,indent=2))

if __name__=='__main__':
    import argparse
    parser=argparse.ArgumentParser(description='Discover public CC0 Korean isolated pronunciation metadata')
    parser.add_argument('--run',action='store_true')
    if parser.parse_args().run:main()
    else:parser.print_help()
