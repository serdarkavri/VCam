import sys, os, re, zipfile, urllib.request, xml.etree.ElementTree as ET
BASE="https://dl.google.com/dl/android/maven2/"
OUT=sys.argv[1]
roots=[a.split(":") for a in sys.argv[2:]]
NS={'m':'http://maven.apache.org/POM/4.0.0'}
def vkey(v):
    parts=re.split(r'[.\-]',v); k=[]
    for p in parts:
        k.append((0,int(p)) if p.isdigit() else (-1,p))
    return k
chosen={}  # (g,a)->version
queue=list(roots)
seen=set()
def fetch(path):
    try:
        return urllib.request.urlopen(BASE+path,timeout=60).read()
    except Exception as e:
        return None
while queue:
    g,a,v=queue.pop(0)
    if (g,a) in chosen and vkey(chosen[(g,a)])>=vkey(v) and (g,a,v) in seen: continue
    if (g,a) in chosen and vkey(chosen[(g,a)])>vkey(v): continue
    chosen[(g,a)]=v
    if (g,a,v) in seen: continue
    seen.add((g,a,v))
    pom=fetch("%s/%s/%s/%s-%s.pom"%(g.replace('.','/'),a,v,a,v))
    if not pom: continue
    root=ET.fromstring(pom)
    for d in root.findall('.//m:dependencies/m:dependency',NS):
        dg=d.find('m:groupId',NS).text; da=d.find('m:artifactId',NS).text
        dv=d.find('m:version',NS); sc=d.find('m:scope',NS)
        if dv is None or sc is None: continue
        if sc.text not in ('compile','runtime'): continue
        if not (dg.startswith('androidx') or dg.startswith('com.google.android')): continue
        if '$' in dv.text: continue
        queue.append((dg,da,dv.text))
os.makedirs(OUT,exist_ok=True)
for (g,a),v in sorted(chosen.items()):
    d=os.path.join(OUT,"%s__%s"%(g,a))
    if os.path.exists(d): continue
    data=fetch("%s/%s/%s/%s-%s.aar"%(g.replace('.','/'),a,v,a,v))
    if not data: print("jar/none:",g,a,v); continue
    os.makedirs(d)
    p=d+".aar"; open(p,'wb').write(data)
    zipfile.ZipFile(p).extractall(d)
    os.remove(p)
    print("aar:",g,a,v, "res" if os.path.isdir(d+"/res") else "nores")
