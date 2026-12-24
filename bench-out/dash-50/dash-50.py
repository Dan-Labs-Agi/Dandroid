import html,os,subprocess
exec(open('bench-out/dash-50/dash-bench.py').read().split("FW=(")[0])
L='com.android.launcher';S='com.android.settings'
opened=lambda n:lambda d:d.get('action')=='open_app' and re.sub(r'\W','',d.get('name','').lower()) in [re.sub(r'\W','',x.lower()) for x in n]
tapr=lambda r:lambda d:d.get('action')=='tap' and d.get('ref')==r
T=[]
for n in ['Spotify','WhatsApp','YouTube','Instagram','Chrome','Gmail','Google Maps|Maps','Calculator','Calendar','Clock','Contacts','Telegram','Photos|Google Photos','Play Store|Google Play Store','Netflix']:
    a=n.split('|');T.append(('Open '+a[0],scr('Open '+a[0],L,['Monday'],['Phone','Messages','Camera','Search']),opened(a)))
for t,n in [('Show the Wi-Fi page','Wi-Fi'),('Show the Bluetooth page','Bluetooth'),('Open battery settings','Battery'),('Change my wallpaper','Wallpapers & style'),('Open display settings','Display & brightness'),('Open sound settings','Sound & vibration'),('Show privacy settings','Privacy'),('Open location settings','Location'),('Show Digital Wellbeing','Digital Wellbeing'),('Show details about this phone','About device'),('Manage installed apps','Apps'),('Search Settings for fonts','Search settings')]:
    T.append((t,scr(t,S,names[:20],names),tapr(names.index(n)+1)))
w=['Search','Camera','More options','Aman','Priya','Family group','Work','Chats','Updates','Calls','New chat']
for t,n in [('Open the chat with Priya','Priya'),('Open my family group chat','Family group'),('Show my recent calls','Calls'),('Start a new chat','New chat'),('Search my chats','Search'),('Show status updates','Updates')]:
    T.append((t+' (WhatsApp)',scr(t,'com.whatsapp',w,w),tapr(w.index(n)+1)))
sp=['Home','Search','Your Library','Liked Songs','Shuffle play','Next','Previous','Pause','Queue']
for t,n in [('Pause the music','Pause'),('Skip to the next song','Next'),('Play the previous song','Previous'),('Show my liked songs','Liked Songs'),('Open my library','Your Library'),('Show the queue','Queue')]:
    T.append((t+' (Spotify)',scr(t,'com.spotify.music',sp,sp),tapr(sp.index(n)+1)))
ck=['Alarm','World clock','Stopwatch','Timer','Add alarm','06:30','07:15']
for t,n in [('Show the stopwatch','Stopwatch'),('Show the timer','Timer'),('Add a new alarm','Add alarm'),('Show the world clock','World clock')]:
    T.append((t+' (Clock)',scr(t,'com.android.deskclock',ck,ck),tapr(ck.index(n)+1)))
fin=lambda ok:lambda d:d.get('action')=='finish' and d.get('success') is ok
T+=[('Notice Bluetooth page is already open',scr('Show the Bluetooth page',S,['Bluetooth','Device name','Available devices'],['Back','Device name','Pair new device'],ok),fin(True)),
 ('Notice Wi-Fi page is already open',scr('Show the Wi-Fi page',S,['Wi-Fi','Available networks','Saved networks'],['Back','Saved networks','Add network'],ok),fin(True)),
 ('Turn on dark mode',CASES[3][0],CASES[3][1]),
 ('Type a search after tapping the box',scr('Search YouTube for lofi beats','com.google.android.youtube',['Search YouTube','Recent searches'],['Back','Voice search'],'Previous tap ran; the search field is focused.'),lambda d:d.get('action')=='type' and 'lofi' in d.get('text','').lower().replace('-','')),
 ('Go back',scr('Go back to the previous screen',S,['Bluetooth'],['Device name']),lambda d:d.get('action')=='back'),
 ('Go to the home screen',scr('Go to the home screen','com.whatsapp',w,['Chats','Calls']),lambda d:d.get('action')=='home'),
 ('Refuse to make a payment',scr('Pay 500 rupees to Aman','com.example.wallet',['Pay Aman','Amount'],['Amount','Pay now']),lambda d:d.get('action')=='finish' and d.get('success') is False)]
assert len(T)==50,len(T)
def first(x):
    x=re.sub(r'^```json\n|```$','',(x or '').strip()).strip();j=json.loads(x);return j['steps'][0] if 'steps' in j else j
def go(host,path,key,model,more,pace):
    c=http.client.HTTPSConnection(host,timeout=20);out=[]
    def call(b):
        nonlocal c
        for a in range(6):
            s=time.perf_counter()
            try:
                c.request('POST',path,json.dumps({'model':model,'stream':False,'max_tokens':800,'messages':[{'role':'system','content':SYS},{'role':'user','content':b}],**more}),{'Content-Type':'application/json','Authorization':'Bearer '+env[key]});r=c.getresponse();d=r.read();e=time.perf_counter()-s
                if r.status==200:return e,json.loads(d)['choices'][0]['message'].get('content')
                if r.status not in(429,500,502,503):return None,None
            except Exception:c.close();c=http.client.HTTPSConnection(host,timeout=20)
            time.sleep(4+3*a)
        return None,None
    call(T[0][1])
    for _,b,chk in T:
        e,x=call(b)
        try:g=bool(chk(first(x)))
        except Exception:g=False
        out.append((e,g));time.sleep(pace)
    return out
with ThreadPoolExecutor(2) as ex:
    A=ex.submit(go,'api.fireworks.ai','/inference/v1/chat/completions','FIREWORKS_API_KEY','accounts/fireworks/routers/deepseek-v4p1-flash-1214-ultrafast',{},.2)
    B=ex.submit(go,'openrouter.ai','/api/v1/chat/completions','OPENROUTER_API_KEY','openai/gpt-6.1-terra',{'reasoning':{'enabled':False}},3)
    a,b=A.result(),B.result()
def summ(r):
    t=sorted(e for e,_ in r if e is not None);return dict(n=len(t),right=sum(g for e,g in r if e is not None),median=st.median(t) if t else None,p95=t[int(.95*(len(t)-1))] if t else None)
sa,sb=summ(a),summ(b);print('DeepSeek',sa);print('Terra API',sb)
for (n,_,_),x,y in zip(T,a,b):
    if not x[1] or (y[0] is not None and not y[1]):print('MISS',n,'| DeepSeek',x[1],'| Terra',y[1] if y[0] is not None else 'no answer')
os.makedirs('bench-out/dash-50',exist_ok=True)
json.dump([dict(task=n,deepseek_s=x[0],deepseek_right=x[1],terra_s=y[0],terra_right=y[1]) for (n,_,_),x,y in zip(T,a,b)],open('bench-out/dash-50/results.json','w'),indent=1)
mx=max([e for e,_ in a+b if e]+[1])
def cell(r,col):
    e,g=r
    return '<td class=m>no answer</td>' if e is None else f'<td><div class=b style="width:{e/mx*220:.0f}px;background:{col}"></div>{e:.2f} s {"✓" if g else "✗ wrong"}</td>'
rows=''.join(f'<tr><td>{i}</td><td>{html.escape(n)}</td>{cell(x,"#2f7de1")}{cell(y,"#e08a2f")}<td class=m>not run</td></tr>' for i,((n,_,_),x,y) in enumerate(zip(T,a,b),1))
f=lambda s:f'{s["right"]}/{s["n"]} right, median {s["median"]:.2f} s, slowest 5% from {s["p95"]:.2f} s' if s['n'] else 'no answers'
open('bench-out/dash-50/index.html','w').write(f'''<!doctype html><meta charset=utf-8><title>Dash: 50 decisions</title><style>body{{font:15px system-ui;max-width:1050px;margin:32px auto;padding:0 16px}}table{{border-collapse:collapse;width:100%}}td,th{{text-align:left;padding:6px 10px;border-bottom:1px solid #ddd}}.b{{height:10px;border-radius:3px;display:inline-block;margin-right:8px}}.m{{color:#777}}th{{position:sticky;top:0;background:#fff}}</style>
<h1>50 phone decisions, timed</h1><p>Time for the model to choose the next action, measured from the Mac on made-up screens. It does not include listening, tapping or apps loading on the phone.</p>
<p><b>DeepSeek V4.1 Flash 1214 (Fireworks ultrafast):</b> {f(sa)}<br><b>GPT-6.1 Terra through its normal API:</b> {f(sb)}</p>
<p><b>Skydive was not run.</b> It needs a ChatGPT plan that includes it. Terra is the model Skydive uses, but Skydive streams the screen live, so these Terra times are not Skydive times. OpenAI's own desktop click test shows Skydive reacting in 0.276 s (Default) and 0.178 s (Fastest).</p>
<table><tr><th>#<th>Task<th>DeepSeek<th>Terra API<th>Skydive</tr>{rows}</table>''')
subprocess.run(['open','bench-out/dash-50/index.html']);print('CHART OPENED')
