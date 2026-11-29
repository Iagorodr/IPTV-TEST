import json, os, re, urllib.request, collections
H={"Api-Key":os.environ["OS_KEY"],"User-Agent":"IPTVROD v1.0","Accept":"application/json","Content-Type":"application/json"}
def req(p,body=None,tok=None):
    h=dict(H)
    if tok: h["Authorization"]="Bearer "+tok
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,data=json.dumps(body).encode() if body else None,headers=h)))
tok=req("/login",{"username":os.environ["OS_USER"],"password":os.environ["OS_PASS"]})["token"]
def first(lang,s,e):
    d=req("/subtitles?languages=%s&parent_imdb_id=2531336&season_number=%d&episode_number=%d"%(lang,s,e))["data"]
    return d[0]["attributes"]["files"][0]["file_id"]
TS=re.compile(r"(\d+):(\d+):(\d+)[,.](\d+)")
def starts(fid):
    l=req("/download",{"file_id":fid,"sub_format":"srt"},tok)["link"]
    t=urllib.request.urlopen(urllib.request.Request(l,headers={"User-Agent":"IPTVROD v1.0"})).read().decode("utf-8","ignore")
    o=[]
    for ln in t.splitlines():
        if "-->" in ln:
            m=TS.search(ln.split("-->")[0])
            if m: h,mi,se,fr=m.groups();o.append(int(h)*3600000+int(mi)*60000+int(se)*1000+int(fr.ljust(3,"0")[:3]))
    print("cues",fid,len(o),o[-1] if o else 0);return sorted(o)
def match(a,b):
    v=collections.Counter()
    for t in a:
        for x in b:
            if abs(x-t)<=20000: v[round((x-t)/250)]+=1
    best=(0,0)
    for k,_ in v.most_common(6):
        off=k*250;hit=sum(1 for t in a if any(abs(x-(t+off))<=450 for x in b))
        best=max(best,(hit/len(a),off))
    return best
fr31=starts(12731114); pt31=starts(8340450); pt11=starts(first("pt-br",1,1)); fr11=starts(first("fr",1,1)); pt32=starts(first("pt-br",3,2))
print("fr31 vs pt31",match(fr31,pt31)); print("fr31 vs pt11",match(fr31,pt11)); print("fr11 vs pt11",match(fr11,pt11)); print("fr11 vs pt31",match(fr11,pt31)); print("pt32 vs pt31",match(pt32,pt31)); print("pt31 vs fr11",match(pt31,fr11))
