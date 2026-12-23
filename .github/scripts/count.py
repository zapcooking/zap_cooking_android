import glob,sys,xml.etree.ElementTree as E
t=0;f=[]
for x in glob.glob('app/build/test-results/**/*.xml',recursive=True):
    for c in E.parse(x).iter('testcase'):
        t+=1
        for y in c.findall('failure'): f.append(c.get('name')+': '+(y.get('message') or '')[:150].replace('\n',' '))
print(f"RUN {sys.argv[1]}: {t} tests, {len(f)} failed",*f,sep="\n  ",flush=True)
sys.exit(0 if t else 1)
