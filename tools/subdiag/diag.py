import json, os, re, urllib.request, collections
H={"Api-Key":os.environ["OS_KEY"],"User-Agent":"IPTVROD v1.0","Accept":"application/json","Content-Type":"application/json"}
def req(p,body=None,tok=None):
    h=dict(H)
    if tok: h["Authorization"]="Bearer "+tok
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,data=json.dumps(body).encode() if body else None,headers=h)))
tok=req("/login",{"username":os.environ["OS_USER"],"password":os.environ["OS_PASS"]})["token"]
TS=re.compile(r"(\d+):(\d+):(\d+)[,.](\d+)")
def get(lang):
    out=[]
    for d in req("/subtitles?languages=%s&parent_imdb_id=2531336&season_number=3&episode_number=2"%lang)["data"]:
        a=d["attributes"]; out.append((a["files"][0]["file_id"],lang+" "+(a.get("release") or "")[-40:]+(" HI" if a.get("hearing_impaired") else "")))
    return out
subs=get("pt-br")+get("pt-pt")+get("fr")+get("en")[:2]
data={}
for fid,name in subs:
    try:
        l=req("/download",{"file_id":fid,"sub_format":"srt"},tok)["link"]
        t=urllib.request.urlopen(urllib.request.Request(l,headers={"User-Agent":"IPTVROD v1.0"})).read().decode("utf-8","ignore")
    except Exception as e:
        print("FALHOU",fid,name,e); continue
    cues=[]
    for ln in t.splitlines():
        if "-->" in ln:
            m=[int(h)*3600000+int(mi)*60000+int(s)*1000+int(f.ljust(3,"0")[:3]) for h,mi,s,f in TS.findall(ln)]
            if len(m)==2: cues.append(m)
    data[name]=cues
    print("SUB",name,"| falas",len(cues),"| primeira %.1fs"%(cues[0][0]/1000),"| ultima termina %.1fs = %d:%02d"%(cues[-1][1]/1000,cues[-1][1]//60000,cues[-1][1]//1000%60))
names=list(data)
def match(a,b):
    A=[c[0] for c in a]; B=[c[0] for c in b]; v=collections.Counter()
    for t in A:
        for x in B:
            if abs(x-t)<=60000: v[round((x-t)/250)]+=1
    best=(0,0)
    for k,_ in v.most_common(8):
        off=k*250; hit=sum(1 for t in A if any(abs(x-(t+off))<=600 for x in B)); best=max(best,(hit/len(A),off))
    return best
for i in range(len(names)):
    for j in range(i+1,len(names)):
        f,o=match(data[names[i]],data[names[j]])
        print("PAR %.0f%% atraso %+.1fs | %s  X  %s"%(f*100,o/1000,names[i],names[j]))
