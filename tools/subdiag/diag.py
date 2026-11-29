import json, os, urllib.request, urllib.parse
K=os.environ["OS_KEY"]; H={"Api-Key":K,"User-Agent":"IPTVROD v1.0","Accept":"application/json"}
def get(p):
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,headers=H)))
for lang in ("fr","pt-br"):
    q="/subtitles?languages=%s&query=lupin&type=episode&season_number=3&episode_number=2"%lang
    d=get(q); print("==",lang,"total",d.get("total_count"))
    for it in d["data"][:12]:
        a=it["attributes"]; fd=a.get("feature_details",{})
        print(a["files"][0]["file_id"],"|",fd.get("parent_title"),fd.get("parent_tmdb_id"),"S",fd.get("season_number"),"E",fd.get("episode_number"),"|",fd.get("title"),"|",a.get("release"),"| dl",a.get("download_count"),"| ai",a.get("ai_translated"),a.get("machine_translated"))
# login + download top fr
tok=None
try:
    r=urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1/login",data=json.dumps({"username":os.environ["OS_USER"],"password":os.environ["OS_PASS"]}).encode(),headers={**H,"Content-Type":"application/json"},method="POST"))
    tok=json.load(r)["token"]
except Exception as e: print("login",e)
d=get("/subtitles?languages=fr&query=lupin&type=episode&season_number=3&episode_number=2")
fid=d["data"][0]["attributes"]["files"][0]["file_id"]
h={**H,"Content-Type":"application/json"}
if tok: h["Authorization"]="Bearer "+tok
link=json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1/download",data=json.dumps({"file_id":fid,"sub_format":"srt"}).encode(),headers=h,method="POST")))["link"]
txt=urllib.request.urlopen(urllib.request.Request(link,headers={"User-Agent":"IPTVROD v1.0"})).read().decode("utf-8","replace")
print("== file",fid); print(txt[:2500]); print("...", txt[-600:])
