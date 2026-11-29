import json, os, urllib.request, urllib.parse
H={"Api-Key":os.environ["OS_KEY"],"User-Agent":"IPTVROD v1.0","Accept":"application/json"}
def get(p):
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,headers=H)))
r=get("/features?query=lupin&type=tvshow")
for d in r["data"][:8]:
    a=d["attributes"];print("FEAT",d["id"],a.get("title"),a.get("year"),a.get("imdb_id"),a.get("tmdb_id"))
for q in ["query=lupin&type=episode&season_number=3&episode_number=1","query=lupin&type=episode&season_number=3&episode_number=2","parent_imdb_id=2531336&season_number=3&episode_number=1"]:
    for lang in ["fr","pt-br"]:
        r=get("/subtitles?languages=%s&%s"%(lang,q));print("==",lang,q,r.get("total_count"))
        for d in r["data"][:12]:
            a=d["attributes"];f=a.get("feature_details",{})
            print(" ",a["files"][0]["file_id"] if a["files"] else 0,"|",f.get("parent_title"),f.get("title"),f.get("year"),"S",f.get("season_number"),"E",f.get("episode_number"),"pid",f.get("parent_imdb_id"),"|",a.get("release")[:70],a.get("download_count"),a.get("ai_translated"),a.get("machine_translated"))
