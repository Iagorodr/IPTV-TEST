import json, os, re, urllib.request
H={"Api-Key":os.environ["OS_KEY"],"User-Agent":"IPTVROD v1.0","Accept":"application/json","Content-Type":"application/json"}
def req(p,body=None,tok=None):
    h=dict(H)
    if tok: h["Authorization"]="Bearer "+tok
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,data=json.dumps(body).encode() if body else None,headers=h)))
tok=req("/login",{"username":os.environ["OS_USER"],"password":os.environ["OS_PASS"]})["token"]
TS=re.compile(r"(\d+):(\d+):(\d+)[,.](\d+)")
KEY=re.compile(r"passer pour|passe pour|se fait passer|sosie|à ma place|se faire passer|pretend|impersonat|fingindo|se passa|passando por",re.I)
OUT=open("sub_texts.txt","w")
def first(lang,ep):
    for d in req("/subtitles?languages=%s&parent_imdb_id=2531336&season_number=3&episode_number=%d"%(lang,ep))["data"]:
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
for ep in (2,1,3):
    for lang in ("fr","pt-br"):
        try:
            f=first(lang,ep)
            if not f: print("== E%d %s: nenhuma"%(ep,lang)); continue
            l=req("/download",{"file_id":f[0],"sub_format":"srt"},tok)["link"]
            t=urllib.request.urlopen(urllib.request.Request(l,headers={"User-Agent":"IPTVROD v1.0"})).read().decode("utf-8","ignore")
        except Exception as e:
            print("== E%d %s FALHOU %s"%(ep,lang,e)); continue
        cues=parse(t)
        print("== E%d %s id=%s %s | %d falas | termina %s"%(ep,lang,f[0],f[1],len(cues),mmss(cues[-1][1])))
        for c in cues:
            if KEY.search(c[2]): print("   ACHEI %s  %s"%(mmss(c[0]),c[2][:100]))
        for c in cues: OUT.write("E%d|%s|%s|%s\n"%(ep,lang,mmss(c[0]),c[2][:200]))
# rerun2
# r3
