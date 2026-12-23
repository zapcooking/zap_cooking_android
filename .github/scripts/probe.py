import sys
p='app/src/main/kotlin/cooking/zap/app/viewmodel/NoteReviewViewModel.kt'
s=open(p).read(); v=sys.argv[1]
def r(a,b):
    global s
    assert s.count(a)==1,(s.count(a),a); s=s.replace(a,b)
old=v=="old-code"
if old or v=="no-check-after-status": r("error, which counts as pending below: without this it would pay.\n                ensureActive()\n","error\n")
if old or v=="no-check-after-invoice": r("            ensureActive()\n            when (result) {","            when (result) {")
if old or v=="always-on-screen": r("if (newest) {","if (true) {")
if old or v=="always-saved": r("if (newest || savedNow == null || savedNow == savedBefore)","if (true)")
if v=="late-wins": r("if (newest || savedNow == null","if (savedNow == null")
if v=="openings-only": r("val thisPurchase = ++purchase","val thisPurchase = purchase")
if v=="purchases-only": r("        purchase++\n","")
if old:
    a="                    startPoll(api, signer, result.invoiceId, prefs)\n                    routePayment(result.bolt11, wallet)\n"
    r(a,"                    if (_state.value.phase == NoteReview.Phase.PAYING) {\n"+a+"                    }\n")
open(p,'w').write(s)
