import json, os, urllib.request
H={"Api-Key":os.environ["OS_KEY"],"User-Agent":"IPTVROD v1.0","Accept":"application/json"}
def get(p):
    return json.load(urllib.request.urlopen(urllib.request.Request("https://api.opensubtitles.com/api/v1"+p,headers=H)))
def show(title,p):
    r=get(p); print("==",title,"| total",r.get("total_count"),"| paginas",r.get("total_pages"),"| nesta",len(r["data"]))
    for d in r["data"][:40]:
        a=d["attributes"];f=a.get("feature_details",{})
        print("  ",a["language"],"|",f.get("parent_title"),"S",f.get("season_number"),"E",f.get("episode_number"),"|",(a.get("release") or "")[:62],"|dl",a.get("download_count"),"|arquivos",len(a["files"]),"|ai",a.get("ai_translated"),"|hi",a.get("hearing_impaired"))
for lang in ["pt-br","fr","pt-pt","en"]:
    show("texto lupin T3E2 "+lang,"/subtitles?languages=%s&query=lupin&type=episode&season_number=3&episode_number=2"%lang)
    show("imdb 2531336 T3E2 "+lang,"/subtitles?languages=%s&parent_imdb_id=2531336&season_number=3&episode_number=2"%lang)
show("sem idioma imdb T3E2 (so contagem)","/subtitles?parent_imdb_id=2531336&season_number=3&episode_number=2")
show("pt-br lupin so por texto, sem filtro de ep","/subtitles?languages=pt-br&query=lupin%20s03e02")
