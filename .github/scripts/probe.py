import sys
v=sys.argv[1]; P='app/src/main/kotlin/cooking/zap/app/'
def r(f,*subs):
    s=open(P+f).read()
    for a,b in subs:
        assert s.count(a)==1,(s.count(a),a); s=s.replace(a,b)
    open(P+f,'w').write(s)
block="            if (MuteRepository.isAppBlocked(event)) return\n"
count="            if (events.put(event.id, event) != null"
if v=="no-block": r('repo/RecipeRepository.kt',(block,""))
if v=="block-before-count": r('repo/RecipeRepository.kt',(block,""),(count,block+count))
if v=="end-date-not-checked": r('relay/PostReader.kt',("                until != null && event.created_at > until -> Unit\n",""))
