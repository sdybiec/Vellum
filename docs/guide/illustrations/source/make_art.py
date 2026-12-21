from pathlib import Path
from html import escape
import math,json,subprocess,concurrent.futures
S=Path("work/art/svg"); P=Path("work/art/png")
INK="#2E2A24"; GOLD="#A6762F"; RULE="#C9A96A"; PARCH="#FBF6EA"; WHITE="#FFFFFF"; SUB="#655C4E"; BLUE="#386A90"; BL="#EAF2F7"; GREEN="#44784B"; GL="#EAF4EA"; RED="#A44039"; RL="#FBEDEB"; AMBER="#9B681F"; AL="#FFF0D5"; GREY="#E9E7E2"; GR="#77736C"
W=1200
meta=[]
class Art:
 def __init__(self,num,slug,title,desc,h=480):
  self.num=num;self.slug=slug;self.title=title;self.desc=desc;self.h=h;self.items=[]
  self.r(0,0,W,h,WHITE,WHITE,0)
 def add(self,x): self.items.append(x)
 def r(self,x,y,w,h,fill=WHITE,stroke=RULE,rad=14,sw=2):
  self.add(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{rad}" fill="{fill}" stroke="{stroke}" stroke-width="{sw}"/>')
 def c(self,x,y,r,fill,stroke="none",sw=2):
  self.add(f'<circle cx="{x}" cy="{y}" r="{r}" fill="{fill}" stroke="{stroke}" stroke-width="{sw}"/>')
 def t(self,x,y,s,size=30,color=INK,bold=False,a="start",serif=False):
  self.add(f'<text x="{x}" y="{y}" font-family="{"&apos;Source Serif 4&apos;, serif" if serif else "&apos;Source Sans 3&apos;, sans-serif"}" font-size="{size}" font-weight="{"650" if bold else "400"}" fill="{color}" text-anchor="{a}">{escape(str(s))}</text>')
 def lines(self,x,y,ss,size=27,gap=None,color=INK,a="start",bold=False):
  for i,s in enumerate(ss):self.t(x,y+i*(gap or size*1.2),s,size,color,bold,a)
 def line(self,x1,y1,x2,y2,color=GOLD,sw=3,dash=False):
  self.add(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="{color}" stroke-width="{sw}" stroke-linecap="round" {"stroke-dasharray=\"9 7\"" if dash else ""}/>')
 def arrow(self,x1,y1,x2,y2,color=GOLD,sw=3,dash=False):
  self.line(x1,y1,x2,y2,color,sw,dash); ang=math.atan2(y2-y1,x2-x1);l=12; a1=ang+2.58;a2=ang-2.58
  self.add(f'<path d="M {x2+l*math.cos(a1)} {y2+l*math.sin(a1)} L {x2} {y2} L {x2+l*math.cos(a2)} {y2+l*math.sin(a2)}" stroke="{color}" stroke-width="{sw}" stroke-linecap="round" stroke-linejoin="round" fill="none"/>')
 def label(self,x,y,s,color=GOLD):
  self.t(x,y,s.upper(),23,color,True)
 def card(self,x,y,w,h,title,body=(),fill=PARCH,stroke=RULE,tc=INK,center=False,size=30):
  self.r(x,y,w,h,fill,stroke)
  xx=x+w/2 if center else x+18;an="middle" if center else "start"
  self.t(xx,y+36,title,size,tc,True,an)
  self.lines(xx,y+70,body,25,30,SUB,an)
 def badge(self,x,y,w,text,fill,stroke,color):
  self.r(x,y,w,37,fill,stroke,18,1.5); self.t(x+w/2,y+26,text,22,color,True,"middle")
 def dot(self,x,y,s,fill=GOLD):
  self.c(x,y,19,fill); self.t(x,y+8,s,23,WHITE,True,"middle")
 def save(self):
  name=f"{self.num:02d}-{self.slug}"; svg=f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {self.h}" width="{W}" height="{self.h}"><title>{escape(self.title)}</title><desc>{escape(self.desc)}</desc>'+''.join(self.items)+'</svg>'
  (S/(name+".svg")).write_text(svg);meta.append(dict(id=f"V{self.num:02d}",slug=name,title=self.title,description=self.desc,height=self.h))

# V01: signature editorial graphic, layers of ruled parchment becoming a live graph.
a=Art(1,"every-change-written-to-last","Every change, written to last","The vellum-leaf motif represents changes accumulating as a durable record. An abstract model graph on the top leaf connects identified objects.",295)
a.r(2,2,1196,291,PARCH,RULE,20)
# overlapping page layers, drawn with custom paths
for dx,dy,fill in [(0,34,"#E5D5B1"),(35,18,"#F1E6CD"),(70,0,"#FFFDF8")]:
 x=53+dx;y=32+dy
 a.add(f'<path d="M {x} {y+13} Q {x} {y} {x+13} {y} H {x+333} L {x+377} {y+44} V {y+195} Q {x+377} {y+209} {x+363} {y+209} H {x+13} Q {x} {y+209} {x} {y+195} Z" stroke="{GOLD}" stroke-width="2.5" fill="{fill}"/>')
 for i in range(4):a.line(x+30,y+55+i*32,x+320,y+55+i*32,RULE,1.8)
# graph on top
for x,y,xx,yy in [(223,83,349,129),(223,83,223,190),(349,129,223,190),(349,129,426,193)]:a.line(x,y,xx,yy,GOLD,3)
for x,y,t in [(223,83,"L"),(349,129,"B"),(223,190,"A"),(426,193,"B")]:
 a.c(x,y,23,WHITE,GOLD,3);a.t(x,y+8,t,24,GOLD,True,"middle")
a.t(605,88,"Every change,",48,INK,True,serif=True);a.t(605,143,"written to last.",48,INK,True,serif=True);a.t(605,200,"Model edits become shared history.",28,SUB);a.line(607,231,1105,231,RULE,2)
a.save()

a=Art(2,"files-vs-model-operations","File-based versus model-based version control","A line-based diff compares serialized content; Vellum records a typed feature change on the stable book element b0.",255)
a.r(2,2,580,251,"#F5F4F0",GREY,14);a.r(598,2,600,251,PARCH,RULE,14)
a.label(24,36,"Serialized-file VCS",GR);a.label(620,36,"Vellum · Model operation")
a.t(24,80,"library.xmi",29,INK,True);a.t(620,80,"Book · b0",29,INK,True)
a.r(23,95,536,100,WHITE,GREY,9);a.t(39,130,'− title="Foundation"',29,RED);a.t(39,165,'+ title="Dune"',29,GREEN)
a.r(619,95,555,100,WHITE,RULE,9);a.t(637,130,"AttributeOperation · feature: title",27,GOLD,True);a.t(637,166,"Foundation  →  Dune",29,INK)
a.t(24,228,"Changed text in a serialized file",26,SUB);a.t(620,228,"Target + feature + old value + new value",26,SUB)
a.save()

a=Art(3,"neutral-core","A metamodel-neutral core","Java EMF and Sapwood use Ecore; Rubric and JSON-LD provide other bindings. Model mapping and recording feed one neutral operation engine, which is hosted by Java or transpiled for the browser. Same semantics do not guarantee arbitrary cross-binding compatibility.",565)
for x,title,body,col,f in [(14,"EMF",("Java · Ecore",),BLUE,BL),(312,"Sapwood",("TypeScript · Ecore",),BLUE,BL),(610,"Rubric",("Schema-driven JSON",),GOLD,PARCH),(908,"JSON-LD",("Identified linked data",),GOLD,PARCH)]:
 a.card(x,8,278,94,title,body,f,col,center=True,size=31);a.arrow(x+139,104,x+139,141,col)
a.r(14,144,1172,68,WHITE,RULE);a.t(600,186,"Binding layer  ·  map identity, capture changes, apply model semantics",29,INK,True,"middle")
a.arrow(600,214,600,248)
a.r(14,250,1172,180,PARCH,GOLD,15,3);a.t(600,294,"Vellum Core",42,GOLD,True,"middle",True)
for x,t in [(40,"Neutral Project graph"),(331,"Operation algebra"),(622,"Conflict detection"),(913,"Merge & history")]:
 a.card(x,322,263,83,t,(),WHITE,RULE,center=True,size=23)
a.arrow(418,432,418,466);a.arrow(783,432,783,466)
a.card(101,468,486,84,"Java SDK / local workspace",(),BL,BLUE,center=True,size=28);a.card(613,468,486,84,"Browser SDK / J2CL worker",(),BL,BLUE,center=True,size=28)
a.save()

a=Art(4,"anatomy-of-an-operation","Anatomy of a model element and operation","A Library contains Book b0. A typed attribute operation names that same book, specifies feature title, and carries the prior and new values.",230)
a.card(2,25,218,76,"Library · l0",(),PARCH,RULE,center=True,size=28)
a.arrow(110,102,110,137);a.t(131,128,"contains",21,SUB)
a.card(2,140,218,80,"Book · b0",(),WHITE,RULE,center=True,size=28)
a.arrow(225,177,328,177)
a.r(331,25,395,195,WHITE,RULE);a.label(350,57,"Model element");a.lines(350,96,["id: b0   ·   type: Book","title: Foundation","pages: 255"],28,36,INK)
a.arrow(729,120,785,120)
a.r(788,25,410,195,PARCH,GOLD);a.label(807,57,"Attribute operation")
a.lines(807,96,["element: b0   ·   feature: title","old: Foundation","new: Dune"],28,36,INK)
a.save()

a=Art(5,"parallel-editing","Parallel editing on local replicas","Both Ada and Bob check out v10; Ada creates a local title change while offline and Bob changes a page count. Local changes do not advance server history until an accepted commit.",470)
a.card(390,4,420,100,"Server · v10",("Book b0 · Foundation · 255 pages",),PARCH,RULE,center=True)
a.arrow(485,106,285,158,BLUE);a.arrow(715,106,915,158,BLUE)
a.card(15,164,555,175,"Ada’s workspace",("Base: v10","Set title → Dune","One pending operation"),BL,BLUE)
a.badge(350,180,185,"OFFLINE",AL,RULE,AMBER)
a.card(630,164,555,175,"Bob’s workspace",("Base: v10","Set pages → 300","One pending operation"),BL,BLUE)
a.badge(974,180,185,"ONLINE",GL,GREEN,GREEN)
a.r(15,386,1170,72,PARCH,RULE);a.t(600,430,"Local edits enter shared history only when a commit is accepted.",28,INK,True,"middle")
a.save()

a=Art(6,"offline-and-reconnect","Working offline and reconnecting","Edit and persist a pending log offline; upon reconnect, authenticate as required, try commit, update/rebase if stale, then retry. Pending conflicts may need a decision.",450)
xs=[12,313,614,915]
for i,(x,title,body,fill,stroke) in enumerate(zip(xs,["Online","Offline","Reconnect","Converged"],[("Checkout v10","Local base"),("Edit locally","Persist pending log"),("Reauthenticate","Commit / rebase"),("Accepted commit","Peers update")],[GL,AL,BL,GL],[GREEN,AMBER,BLUE,GREEN])):
 a.card(x,55,273,235,title,body,fill,stroke,center=True)
 a.dot(x+136,27,str(i+1),stroke)
 if i<3:a.arrow(x+274,174,x+298,174,stroke)
 # stage miniature durable or network graphic
 if i==1:
  for j in range(3):a.r(x+58+j*50,206,44,46,WHITE,AMBER,5);a.line(x+67+j*50,220,x+92+j*50,220,AMBER,2);a.line(x+67+j*50,232,x+92+j*50,232,AMBER,2)
 else:
  a.c(x+136,236,22,WHITE,stroke,3);a.line(x+126,236,x+146,236,stroke,3)
a.line(149,332,1052,332,GR,3)
for x in xs:a.c(x+136,332,7,GOLD)
a.t(600,378,"Local work continues while the connection is unavailable.",30,INK,True,"middle")
a.t(600,415,"Stale heads or conflicting operations may require reconciliation before commit.",26,SUB,False,"middle")
a.save()

a=Art(7,"non-conflicting-merge","A non-conflicting model-level merge","Ada retitles Book b0 while Bob changes its page count. Bob commits first; Ada rebases over the new head and commits, preserving both independent feature edits.",414)
a.card(414,4,372,88,"Shared v10",("b0: Foundation · 255 pages",),PARCH,RULE,center=True,size=28)
a.arrow(488,92,282,131,BLUE);a.arrow(711,92,918,131,BLUE)
a.card(20,134,524,104,"Ada · local edit",("title → Dune  (still pending)",),BL,BLUE,center=True)
a.card(656,134,524,104,"Bob · commits v11",("pages → 300",),GL,GREEN,center=True)
a.arrow(282,239,492,271,BLUE);a.arrow(918,239,708,271,GREEN)
a.r(384,272,432,62,PARCH,GOLD);a.t(600,312,"Rebase · commit",30,GOLD,True,"middle")
a.arrow(600,335,600,347)
a.r(274,350,652,62,GL,GREEN);a.t(600,391,"v12 · Dune · 300 pages",32,GREEN,True,"middle")
a.save()

a=Art(8,"conflict-scenarios","Conflict detection scenarios","Four representative operation pairs. Independent features can merge; divergent writes or deletion versus edit require a decision. Two additions to one list are a soft conflict by default: both are kept, and only their order is in question.",475)
rows=[("Set b0.title → Dune","Set b0.pages → 300","Compatible",GL,GREEN),("Set b0.title → Dune","Set b0.title → Solaris","Hard conflict",RL,RED),("Delete b0","Set b0.title → Dune","Hard conflict",RL,RED),("Add b1 to Library.stock","Add b2 to Library.stock","Soft: both kept",AL,AMBER)]
a.label(24,35,"Local operation");a.label(438,35,"Incoming operation");a.label(864,35,"Outcome (default rules)")
for i,(l,r,st,fill,c) in enumerate(rows):
 y=55+i*100;a.r(10,y,1180,89,WHITE,RULE,10)
 a.t(28,y+53,l,26,INK,True);a.t(438,y+53,r,26,INK,True);a.badge(851,y+26,320,st,fill,c,c)
a.save()

a=Art(9,"interactive-conflict-resolution","Interactive conflict resolution","Two clients edit Book b0 title differently. Incoming Dune is at v11; Bob retains local Solaris by selecting Keep Mine, then commits a newly rebased operation to v12. Not a screenshot.",410)
a.card(375,6,450,86,"Base v10",("b0.title = Foundation",),PARCH,RULE,center=True)
a.arrow(488,94,264,133);a.arrow(712,94,936,133)
a.card(18,134,530,101,"Keep Mine",("Bob: Solaris (local pending)",),BL,BLUE,center=True)
a.card(652,134,530,101,"Keep Theirs",("Ada: Dune (committed v11)",),RL,RED,center=True)
a.arrow(283,237,509,276,BLUE);a.line(1000,237,1000,265,RED,3,True);a.t(1000,289,"Not selected",24,RED,True,"middle")
a.r(333,278,534,59,PARCH,GOLD);a.t(600,317,"Example decision: Keep Mine",29,GOLD,True,"middle")
a.arrow(600,338,600,348)
a.r(253,349,694,59,GL,GREEN);a.t(600,388,"Commit v12 · b0.title = Solaris",31,GREEN,True,"middle")
a.save()

a=Art(10,"version-lineage","Version lineage, branching and merging","The trunk continues from v10 through v11 to v12. A feature branch diverges at v10; independent work is merged into trunk to create v12. A label points to v10 without moving that version.",455)
a.label(16,42,"Trunk");a.label(16,320,"Feature branch")
coords=[(190,126,"v10"),(539,126,"v11"),(1010,126,"v12"),(539,314,"f1"),(788,314,"f2")]
a.arrow(219,126,507,126);a.arrow(571,126,980,126);a.arrow(202,150,511,302,BLUE);a.arrow(571,314,758,314,BLUE);a.arrow(815,300,991,153,BLUE)
for x,y,v in coords:
 c=BLUE if v.startswith("f") else GOLD;a.c(x,y,29,WHITE,c,4);a.t(x,y+8,v,25,c,True,"middle")
a.line(190,155,190,182,GOLD,2);a.badge(15,182,188,"Tag: baseline",PARCH,RULE,GOLD)
a.t(540,86,"Commit",27,SUB,False,"middle");a.t(1010,86,"Merge",27,GREEN,True,"middle")
a.t(540,365,"Branch commit",25,SUB,False,"middle");a.t(788,365,"Branch commit",25,SUB,False,"middle")
a.t(600,432,"Branches move; committed versions and tags refer to recorded history.",28,INK,True,"middle")
a.save()

a=Art(11,"end-to-end-architecture","End-to-end architecture","Domain model bindings and workspace SDKs use local persistence and a repository endpoint. The server authenticates and validates commits, coordinates versions, and persists version/snapshot and blob data.",492)
a.card(8,4,362,92,"Domain application",("Model + editor",),BL,BLUE,center=True);a.card(418,4,362,92,"Browser application",("Framework + model",),BL,BLUE,center=True)
a.arrow(189,98,189,133,BLUE);a.arrow(599,98,599,133,BLUE)
a.card(8,136,772,94,"Client workspace + neutral operations",("Local base · pending log · merge engine",),PARCH,GOLD,center=True)
a.arrow(782,181,836,181,BLUE);a.card(838,136,354,94,"Local persistence",("Durable workspace",),BL,BLUE,center=True)
a.arrow(394,231,394,272);a.t(423,262,"Repository endpoint / transport",24,SUB)
a.card(8,274,1184,102,"Vellum server",("Authentication · authorization · commit validation · version coordination",),PARCH,GOLD,center=True)
a.arrow(348,378,348,402);a.arrow(858,378,858,402)
a.card(8,405,580,82,"Version / snapshot persistence",(),WHITE,RULE,center=True,size=28);a.card(612,405,580,82,"Content-addressed blob storage",(),WHITE,RULE,center=True,size=28)
a.save()

a=Art(12,"offline-workspace","The anatomy of an offline workspace","Visible local state combines the last committed base with pending operations. Durable local data and sync metadata enable recovery; the attachment cache is separate from the model graph.",475)
a.r(14,10,1172,445,BL,BLUE,18,3);a.label(40,47,"Local workspace",BLUE)
a.card(40,72,515,118,"Committed base · v10",("Snapshot / materialized model",),WHITE,BLUE)
a.card(645,72,515,118,"Pending log",("Ordered local operations",),AL,AMBER)
a.arrow(298,191,482,230,BLUE);a.arrow(902,191,717,230,AMBER)
a.card(324,232,552,100,"Visible working model",("Base + local operations",),PARCH,GOLD,center=True)
a.card(40,361,515,72,"Sync metadata · base + token",(),WHITE,BLUE,center=True,size=26)
a.card(645,361,515,72,"Attachment staging / cache",(),WHITE,BLUE,center=True,size=26)
a.save()

a=Art(13,"capture-and-replay","Change capture and replay","A model edit becomes a neutral attribute operation; operations and a log message form a change package, sent against its base version; commits are validated and recorded, then peers apply incoming changes through their bindings without echoing the change as a new edit.",475)
stages=[("Domain edit",["Book title","Foundation → Dune"],BL,BLUE),("Record",["Attribute operation","b0.title"],PARCH,GOLD),("Change package",["Ordered operations","+ log message"],PARCH,GOLD),("Peer apply",["Replay via binding","Book title: Dune"],GL,GREEN)]
for i,(title,body,f,c) in enumerate(stages):
 x=10+i*300;a.card(x,43,278,153,title,body,f,c,center=True,size=29)
 if i<2:a.arrow(x+280,121,x+298,121,c)
a.r(312,227,576,119,PARCH,GOLD);a.t(600,265,"Server accepts a commit",31,GOLD,True,"middle");a.t(600,307,"Check base + authorization + structural validity",25,SUB,False,"middle")
a.arrow(750,197,750,226);a.arrow(890,282,1047,282,GREEN);a.arrow(1047,282,1047,197,GREEN)
a.t(600,400,"The receiving binding applies changes without recording them again as local edits.",27,INK,True,"middle")
a.save()

a=Art(14,"java-and-browser","Same merge semantics, different runtimes","Java applications use the SDK directly; browser applications use a TypeScript facade and engine worker hosting the transpiled core, alongside durable browser storage. Both communicate with the repository server.",495)
for x,title,body,col in [(12,"Java application",("EMF / RCP / JSON",),BLUE),(614,"Browser application",("React / Vue / Svelte / other",),BLUE)]:
 a.card(x,4,574,91,title,body,BL,col,center=True)
 a.arrow(x+287,97,x+287,126,col)
a.card(12,128,574,89,"Java workspace SDK",("Durable local workspace",),WHITE,BLUE,center=True);a.card(614,128,574,89,"TypeScript client / Web Worker",("IndexedDB + OPFS",),WHITE,BLUE,center=True)
a.arrow(299,217,299,246,BLUE);a.arrow(901,217,901,246,BLUE)
a.card(12,248,574,90,"Java neutral merge core",(),PARCH,GOLD,center=True);a.card(614,248,574,90,"J2CL-transpiled merge core",(),PARCH,GOLD,center=True)
a.t(299,370,"Same merge semantics",25,SUB,False,"middle");a.t(901,370,"Same merge semantics",25,SUB,False,"middle")
a.arrow(299,382,490,416);a.arrow(901,382,710,416)
a.card(314,418,572,71,"Shared repository server",(),GL,GREEN,center=True)
a.save()

a=Art(15,"binding-contract","Metamodel binding contract","A binding is more than a format converter. It maps round-trip identity, captures operations, applies feature semantics, resolves schema identity, and defines validation; test fidelity before adoption.",488)
a.card(12,8,340,100,"Domain model",("Ecore / Rubric / other",),BL,BLUE,center=True)
a.card(848,8,340,100,"Neutral Project",("Elements / features / IDs",),PARCH,GOLD,center=True)
a.arrow(354,37,846,37,BLUE);a.t(600,27,"map to Project",24,BLUE,True,"middle")
a.arrow(846,88,354,88,GOLD);a.t(600,118,"map back / apply",24,GOLD,True,"middle")
for i,(title,body) in enumerate([("Identity",("Stable IDs",)),("Change capture",("Faithful ops",)),("Semantics",("Containment", "Order / multiplicity")),("Schema identity",("Resolve artifact",)),("Validation",("Conformance", "policy"))]):
 x=12+i*239;a.card(x,153,220,139,title,body,WHITE,RULE,center=True,size=23)
a.r(12,315,1176,144,PARCH,GOLD)
a.t(600,358,"Adoption gate",33,GOLD,True,"middle",True);a.lines(600,394,["Round-trip fidelity  ·  capture and replay  ·  conflict behavior","Identity, schema and semantics must agree for cross-binding editing."],27,33,SUB,"middle")
a.save()

a=Art(16,"snapshot-reconstruction","Snapshots and version reconstruction","A saved snapshot at v20 provides a materialized base. Replay the ordered change packages for v21 through v23 to reconstruct v23 instead of replaying from the earliest version.",455)
a.label(18,35,"Committed history")
for i,x in enumerate([94,296,498,700,902,1104]):
 v=18+i; active=v>=20;c=GOLD if active else GR;a.c(x,113,26,PARCH if active else GREY,c,3);a.t(x,122,f"v{v}",24,c,True,"middle")
 if i<5:a.arrow(x+27,113,x+175,113,c)
a.arrow(498,141,498,211,GOLD)
a.card(18,216,480,112,"Materialized snapshot · v20",("Identified graph at a known version",),PARCH,GOLD,center=True,size=28)
a.arrow(500,273,555,273)
a.card(557,216,625,112,"Replay v21 → v22 → v23",("Apply ordered change packages",),WHITE,RULE,center=True)
a.arrow(869,330,869,361,GREEN)
a.r(564,364,618,65,GL,GREEN);a.t(873,406,"Reconstructed model · v23",30,GREEN,True,"middle")
a.save()

a=Art(17,"vellum-ecosystem","Vellum in the model software ecosystem","Vellum is the history and collaboration framework; Cambium supplies model evolution, Tessera partitioning, and Sapwood live browser Ecore; Rubric is Vellum's own built-in JSON metamodel grammar. Integrations use their relevant adapters.",496)
a.r(338,156,524,170,PARCH,GOLD,20,3);a.t(600,213,"Vellum",48,GOLD,True,"middle",True);a.lines(600,256,["Version and collaborate","on structured models"],29,34,INK,"middle")
for x,y,title,sub,col in [(12,10,"Cambium","Model evolution",GOLD),(848,10,"Tessera","Large-model partitioning",BLUE),(12,380,"Sapwood","Live browser Ecore",BLUE),(848,380,"Rubric (built in)","JSON metamodel grammar",GOLD)]:
 a.card(x,y,340,100,title,(sub,),WHITE,col,center=True)
for x,y,xx,yy,c in [(182,111,338,179,GOLD),(1018,111,862,179,BLUE),(182,379,338,302,BLUE),(1018,379,862,302,GOLD)]:a.arrow(x,y,xx,yy,c)
a.save()

a=Art(18,"integrity-and-validation","Model integrity and validation","Structural validity at the server boundary, metamodel conformance and application invariants are distinct responsibilities. Conflict resolution and a successful commit must not be treated as proof of domain correctness.",465)
for i,(n,title,body,f,c) in enumerate([("1","Repository structural validity",["Operation form · references · base constraints"],PARCH,GOLD),("2","Metamodel conformance",["Types · containment · cardinality · constraints", "Optional server check per writer; binding validator on client."],BL,BLUE),("3","Domain correctness",["Application invariants and business rules","Validate the merged result in the application."],GL,GREEN)]):
 y=8+i*150;a.r(12,y,1176,136,f,c,14);a.dot(60,y+40,n,c);a.t(106,y+45,title,32,INK,True);a.lines(106,y+83,body,27,32,SUB)
a.save()

a=Art(19,"deployment-topology","Production deployment topology","Illustrative fleet: clients connect securely to a load-balanced service; Vellum nodes share durable version, coordination, identity/session and blob services as configured. Monitoring and separately protected administrative access support operations.",500)
for x,title in [(12,"Desktop clients"),(416,"Browser clients"),(820,"SDK / CLI clients")]:
 a.card(x,4,368,70,title,(),BL,BLUE,center=True,size=28);a.arrow(x+184,76,x+184,110,BLUE)
a.r(12,112,1176,66,BL,BLUE);a.t(600,154,"TLS endpoint / load balancer",32,BLUE,True,"middle")
a.arrow(310,180,310,206,BLUE);a.arrow(890,180,890,206,BLUE)
a.card(12,208,560,90,"Vellum server node A",(),PARCH,GOLD,center=True);a.card(628,208,560,90,"Vellum server node B",(),PARCH,GOLD,center=True)
a.arrow(310,300,310,332);a.arrow(890,300,890,332)
a.r(12,335,1176,107,WHITE,RULE)
for x,t,b in [(20,"JDBC","Version / coordination"),(414,"Identity / sessions","Shared as configured"),(808,"Blob storage","Shared volume (vellum.blob.dir)")]:
 a.card(x,345,372,91,t,(b,),WHITE,RULE,center=True,size=27)
a.t(600,482,"Health, metrics, audit and restricted administration across the fleet.",27,SUB,True,"middle")
a.save()

a=Art(20,"binary-attachment-lifecycle","Binary attachment lifecycle","File bytes are staged locally, hashed, uploaded before an operation referencing the hash is committed, and retrieved or cached by peers. The model carries a reference rather than the binary payload.",480)
for i,(title,body,fc,c) in enumerate([("Stage file",("Local pending folder","or browser storage"),BL,BLUE),("Hash + upload",("SHA-256 key","Stream bytes"),PARCH,GOLD),("Commit",("Model stores","compact blob ref"),PARCH,GOLD),("Read / cache",("Peer resolves hash","retrieves bytes"),GL,GREEN)]):
 x=12+i*300;a.card(x,22,276,158,title,body,fc,c,center=True,size=28)
 if i<3:a.arrow(x+278,102,x+298,102,c)
a.arrow(447,182,447,221,GOLD);a.arrow(747,182,747,221,GOLD)
a.card(12,224,570,125,"Blob store",("hash → binary content","Deduplicated by content"),WHITE,RULE,center=True)
a.card(618,224,570,125,"Versioned model",("File node · blobHash → hash","Only the reference is versioned"),WHITE,RULE,center=True)
a.arrow(616,286,584,286,GREEN,dash=True)
a.r(12,389,1176,68,AL,AMBER);a.t(600,431,"Upload the bytes before committing the reference; retain pending files until safe.",27,INK,True,"middle")
a.save()

Path("work/art/manifest.json").write_text(json.dumps(meta,indent=2))
def render(m):
 svg=S/(m["slug"]+".svg");png=P/(m["slug"]+".png")
 subprocess.run(["inkscape",str(svg),"--export-type=png","--export-filename="+str(png),"--export-width=2400"],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:list(ex.map(render,meta))
print("Rendered",len(meta),"original SVG and PNG illustrations")
