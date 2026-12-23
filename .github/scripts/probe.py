import sys
p='app/src/main/kotlin/cooking/zap/app/viewmodel/NoteReviewViewModel.kt'
s=open(p).read(); v=sys.argv[1]
parts=s.split("                ensureActive()\n"); assert len(parts)==2
def status(s): return s.replace("                ensureActive()\n","",1)
def invoice(s):
    a="            ensureActive()\n            when (result) {"; assert s.count(a)==1
    return s.replace(a,"            when (result) {")
if v in("no-check-after-status","old-code"): s=status(s)
if v in("no-check-after-invoice","old-code"): s=invoice(s)
if v=="old-code":
    a="                    startPoll(api, signer, result.invoiceId, prefs)\n                    routePayment(result.bolt11, wallet)\n"; assert s.count(a)==1
    s=s.replace(a,"                    if (_state.value.phase == NoteReview.Phase.PAYING) {\n"+a+"                    }\n")
open(p,'w').write(s)
