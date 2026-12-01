import json, os, re, urllib.request
H={"Api-Key":os.environ["OS_KEY"],"User-Agent":"IPTVROD v1.0","Accept":"application/json","Content-Type":"application/json"}
def req(p,body=None,tok=None):
    h=dict(H)
    if tok: h["Authorization"]="Bearer "+tok
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,data=json.dumps(body).encode() if body else None,headers=h)))
tok=req("/login",{"username":os.environ["OS_USER"],"password":os.environ["OS_PASS"]})["token"]
TS=re.compile(r"(\d+):(\d+):(\d+)[,.](\d+)")
KEY=re.compile(r"genre de p[èe]re|quel p[èe]re|type de p[èe]re|aventure",re.I)
def first(lang,s,ep):
    for d in req("/subtitles?languages=%s&parent_imdb_id=2531336&season_number=%d&episode_number=%d"%(lang,s,ep))["data"]:
        a=d["attributes"]
        if a.get("foreign_parts_only"): continue
        return a["files"][0]["file_id"],(a.get("release") or "")[-40:]
    return None
def parse(t):
    cues=[];cur=None
    for ln in t.splitlines():
        if "-->" in ln:
            m=[int(h)*3600000+int(mi)*60000+int(s)*1000+int(f.ljust(3,"0")[:3]) for h,mi,s,f in TS.findall(ln)]
            cur=[m[0],m[1],""] ; cues.append(cur)
        elif cur is not None and ln.strip() and not ln.strip().isdigit():
            cur[2]+=ln.strip()+" "
    return cues
def mmss(ms): return "%d:%02d"%(ms//60000,ms//1000%60)
OUT=open("sub_texts.txt","w")
for s,ep in [(2,2),(2,1),(2,3),(2,4),(2,5),(1,2),(1,1),(1,3),(1,4),(1,5)]:
    try:
        f=first("fr",s,ep)
        if not f: print("== S%dE%d: nenhuma"%(s,ep)); continue
        l=req("/download",{"file_id":f[0],"sub_format":"srt"},tok)["link"]
        t=urllib.request.urlopen(urllib.request.Request(l,headers={"User-Agent":"IPTVROD v1.0"})).read().decode("utf-8","ignore")
    except Exception as e:
        print("== S%dE%d FALHOU %s"%(s,ep,e)); continue
    cues=parse(t)
    print("== S%dE%d %s | %d falas | termina %s"%(s,ep,f[1],len(cues),mmss(cues[-1][1])))
    for c in cues:
        OUT.write("S%dE%d|%s|%s\n"%(s,ep,mmss(c[0]),c[2][:200]))
        if KEY.search(c[2]): print("   ACHEI %s  %s"%(mmss(c[0]),c[2][:110]))
