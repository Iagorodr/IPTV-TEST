import json, os, re, urllib.request
K=os.environ["OS_KEY"]; H={"Api-Key":K,"User-Agent":"IPTVROD v1.0","Accept":"application/json"}
B="https://api.opensubtitles.com/api/v1"
def get(p): return json.load(urllib.request.urlopen(urllib.request.Request(B+p,headers=H)))
tok=None
try:
    tok=json.load(urllib.request.urlopen(urllib.request.Request(B+"/login",data=json.dumps({"username":os.environ["OS_USER"],"password":os.environ["OS_PASS"]}).encode(),headers={**H,"Content-Type":"application/json"},method="POST")))["token"]
except Exception as e: print("login",e)
def dl(fid):
    h={**H,"Content-Type":"application/json"}
    if tok: h["Authorization"]="Bearer "+tok
    r=json.load(urllib.request.urlopen(urllib.request.Request(B+"/download",data=json.dumps({"file_id":fid,"sub_format":"srt"}).encode(),headers=h,method="POST")))
    print("remaining",r.get("remaining"))
    return urllib.request.urlopen(urllib.request.Request(r["link"],headers={"User-Agent":"IPTVROD v1.0"})).read().decode("utf-8","replace")
def info(txt):
    cues=re.findall(r"(\d+:\d+:\d+)[,.]\d+ --> (\d+:\d+:\d+)[,.]\d+\s*\n(.*?)\n\n",txt+"\n\n",re.S)
    print("cues",len(cues),"first",cues[0][0] if cues else None,"last end",cues[-1][1] if cues else None)
    for c in cues[:8]: print("  ",c[0],c[2].replace("\n"," / ")[:110])
for s in (2,3):
  for e in (1,2):
    for lang in ("fr","pt-br"):
        d=get("/subtitles?languages=%s&query=lupin&type=episode&season_number=%d&episode_number=%d"%(lang,s,e))
        for it in d["data"][:1]:
            a=it["attributes"]; print("\n=== S%dE%d %s"%(s,e,lang),a["release"],"fid",a["files"][0]["file_id"])
            try: info(dl(a["files"][0]["file_id"]))
            except Exception as ex: print("ERR",ex)
