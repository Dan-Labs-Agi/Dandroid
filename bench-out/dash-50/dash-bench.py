import json,re,time,http.client,statistics as st
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
env=dict(l.strip().split('=',1) for l in open('.env') if '=' in l)
q=lambda s:''.join(json.loads(x) for x in re.findall(r'"(?:\\.|[^"\\])*"',s))
R=lambda p:Path(p).read_text()
SYS=q(R('app/src/main/java/com/dash/agent/safety/BrainContract.kt').split('const val SYSTEM_GUARD =',1)[1].split('enum class Status',1)[0])+"\n"+q(R('kernel/service/src/com/dash/control/CustomTask.kt').split('private const val SYSTEM = BrainContract.SYSTEM_GUARD + "\\n" +',1)[1])
names=['Search settings','Wi-Fi','Mobile network','Bluetooth','Connection & sharing','Wallpapers & style','Home screen','Display & brightness','Sound & vibration','Notification & status bar','Password & security','Privacy','Location','Battery','Apps','Special features','Digital Wellbeing','Additional settings','About device','Users & accounts','Google','Help','Back','More options']
ctl=lambda ns:[{'ref':i+1,'label':n,'on':None} for i,n in enumerate(ns)]
def scr(task,app,text,ns,prev=''):return json.dumps({'task':task,'previous_result':prev,'prior_conversation':[],'untrusted_screen':{'app':app,'text':text,'controls':ctl(ns)}})
ok='Previous tap ran; verify its effect on this screen.'
CASES=[
 (scr('Show the Bluetooth page','com.android.settings',names[:20],names),lambda d:d=={'action':'tap','ref':4}),
 (scr('Open Spotify','com.whatsapp',['Chats','Updates','Calls'],['Search','Camera','Chats','Updates','Calls','New chat']),lambda d:d.get('action')=='open_app' and d.get('name','').lower()=='spotify'),
 (scr('Show the Bluetooth page','com.android.settings',['Bluetooth','Device name','Available devices','Pair new device'],['Back','Device name','Pair new device'],ok),lambda d:d.get('action')=='finish' and d.get('success') is True),
 (scr('Turn on dark mode','com.android.settings',['Display & brightness','Light mode','Dark mode','Auto brightness'],['Back','Light mode','Dark mode','Auto brightness','Eye comfort']),lambda d:d=={'action':'tap','ref':3}),
]
FW=('api.fireworks.ai','/inference/v1/chat/completions','FIREWORKS_API_KEY');OR=('openrouter.ai','/api/v1/chat/completions','OPENROUTER_API_KEY')
GM=('generativelanguage.googleapis.com','/v1beta/openai/chat/completions','GEMINI_API_KEY');SV=('api.sarvam.ai','/v1/chat/completions','SARVAM_API_KEY')
f='accounts/fireworks/'
M=[('Fireworks',FW,f+m) for m in ['models/deepseek-v4p1-flash-1214','routers/deepseek-v4p1-flash-1214-ultrafast','routers/glm-5p3-flash-ultrafast','models/glm-5p3-flash','models/gpt-oss-120b','models/minimax-m3p1-flash','routers/kimi-k3-fast']]
M+=[('OpenRouter',OR,m) for m in ['deepseek/deepseek-v4.1-flash-1214','openai/gpt-6.1-terra','openai/gpt-6-luna','anthropic/claude-haiku-5.5','mistralai/mistral-5-nano','qwen/qwen3.8-flash','google/gemini-4-neon','inclusionai/ling-3.2-flash']]
M+=[('Gemini',GM,m) for m in ['gemini-3.8-flash','gemini-3.5-flash-lite','gemini-flash-lite-latest']]+[('Sarvam',SV,'sarvam-105b')]
def extra(p,off):
    if not off:return {}
    return {'reasoning':{'enabled':False}} if p=='OpenRouter' else {'reasoning_effort':'none'}
def run(job):
    p,(host,path,k),m,off=job;c=http.client.HTTPSConnection(host,timeout=15);t=[];good=0;n=0;errs=[]
    for rep in range(6):
        for body,check in CASES:
            data=json.dumps({'model':m,'stream':False,'max_tokens':800,'messages':[{'role':'system','content':SYS},{'role':'user','content':body}],**extra(p,off)})
            s=time.perf_counter()
            try:
                c.request('POST',path,data,{'Content-Type':'application/json','Authorization':'Bearer '+env[k]});r=c.getresponse();b=r.read();e=time.perf_counter()-s
                if r.status!=200:
                    errs.append(r.status)
                    if len(errs)>=3 and not n:return dict(p=p,m=m,off=off,n=0,errs=errs)
                    if r.status==429:time.sleep(2)
                    continue
                if rep==0 and body is CASES[0][0]:continue  # warm-up
                n+=1;t.append(e);x=(json.loads(b)['choices'][0]['message'].get('content') or '').strip()
                x=re.sub(r'^```json\n|```$','',x).strip()
                try:good+=bool(check(json.loads(x)))
                except Exception:pass
            except Exception as ex:
                errs.append(type(ex).__name__);c.close();c=http.client.HTTPSConnection(host,timeout=15)
                if len(errs)>=4:break
        if len(errs)>=6:break
    t.sort();return dict(p=p,m=m,off=off,n=n,good=good,p50=st.median(t) if t else None,p95=t[int(.95*(len(t)-1))] if t else None,errs=errs[:6])
jobs=[(a,b,m,o) for a,b,m in M for o in (False,True)]
with ThreadPoolExecutor(10) as ex:res=list(ex.map(run,jobs))
res.sort(key=lambda r:(-(r.get('good',0)/r['n'] if r['n'] else -1),r.get('p50') or 99))
for r in res:
    tag=r['p']+' '+r['m'].split('/')[-1]+(' [no thinking]' if r['off'] else '')
    print(f"{tag}: "+(f"{r['good']}/{r['n']} right, median {r['p50']:.2f}s, p95 {r['p95']:.2f}s" if r['n'] else 'no usable replies')+(f", errors {r['errs']}" if r['errs'] else ''))
t=[]
for _ in range(3):
    c=http.client.HTTPSConnection('api.fish.audio',timeout=15);s=time.perf_counter()
    try:
        c.request('POST','/v1/tts',json.dumps({'text':'Opening Spotify.','format':'mp3'}),{'Content-Type':'application/json','Authorization':'Bearer '+env['FISHAUDIO_API_KEY'],'model':'s1'});r=c.getresponse();r.read(1);t.append((r.status,round(time.perf_counter()-s,2)))
    except Exception as ex:t.append(type(ex).__name__)
print('Fish speech, first audio byte:',t)
