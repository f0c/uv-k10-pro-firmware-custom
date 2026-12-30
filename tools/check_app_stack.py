#!/usr/bin/env python3
"""UV-K10 Pro: does every overlay app fit the stack? Run after compile-firmware.sh K10
and APP_TARGET=k10 compile-app.sh:  python3 tools/check_app_stack.py

Reads the frames out of the disassembly and adds up, at the worst: what is on the
stack when an app starts, the app's own deepest path, the deepest firmware service
(get_key, with a phone command in it) at any of its service calls, and the interrupts."""
import glob, os, re, shutil, subprocess, sys
sys.setrecursionlimit(9000)
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OD = next((x for x in (shutil.which('arm-none-eabi-objdump'), shutil.which('llvm-objdump'),
                       '/opt/homebrew/opt/llvm/bin/llvm-objdump') if x and os.path.exists(x)), None)
if not OD:
    sys.exit('no objdump')
GET_KEY = 44      # offsetof(app_api_t, get_key)
K10_APRS = 456    # k10_aprs
APRS_CTL = 420    # aprs_ctl
OTHER = 360     # the deepest other service (transmit end, APRS log, GPS position)
IRQ = 380       # USB, SysTick, USART3 and DMA nested, with the hardware frames
# reached by the phone's other commands only: uart.c does not run them under an app
NOT_IN_APP = ('PROTO_Tune', 'CalTx', 'StopTx', 'SiTune', 'SiRemote', 'SiStop', 'LiveTune',
              'CRASH_Save', 'SlotErase', 'SlotWrite', 'SlotRead', 'WriteBufferPhys.', 'ScheduleAprs', 'SETTINGS_', 'RADIO_')

def load(elf):
    L=subprocess.run([OD,'-d',elf],capture_output=True,text=True,check=True).stdout.split('\n'); fn={};cur=None;words={}
    # literal words
    rows=[]; sec=None                   # the leaves of a paged app share addresses: words are per section
    for l in L:
        if l.startswith('Disassembly of section'): sec=l
        m=re.match(r'^\s*([0-9a-f]+):\s+((?:[0-9a-f]{2,8} ?)+)\s*(.*)$',l)
        if m:
            a=int(m[1],16); h=m[2].split(); rows.append((a,h))
            for t in h:
                n=len(t)//2; v=int(t,16)
                if n==1 and len(h)>=2 and all(len(x)==2 for x in h):     # llvm: literals byte by byte, low first
                    words[sec,a&~1]=words.get((sec,a&~1),0)&(0xff if a&1 else 0)|v<<8*(a&1)
                elif n==4: words[sec,a]=v&0xffff; words[sec,a+2]=v>>16
                elif n==2: words[sec,a]=v
                a+=n
    L=[re.sub(r'\[(r\d+)\]',r'[\1, #0]',l) for l in L]      # llvm leaves the 0 out
    reg={}
    leaf=''                             # the leaves have functions of the same name: step -> .leaf2:step
    fa={}                               # and share addresses: a call goes by address, llvm names one of another leaf
    for l in L:
        if l.startswith('Disassembly of section'): sec=l; leaf=re.search(r'\.leaf\d+:|$',l)[0]; continue
        m=re.match(r'^([0-9a-f]+) <(.+)>:',l)
        if m: fa.setdefault(int(m[1],16),{}).setdefault(leaf,set()).add(leaf+m[2])
    def to(a):                          # a leaf reaches itself and the root, the root any leaf that has a function there
        f=fa.get(a,{})
        return f.get(leaf) or f.get('') or (set() if leaf else set().union(*f.values()))
    for l in L:
        if l.startswith('Disassembly of section'): sec=l; leaf=re.search(r'\.leaf\d+:|$',l)[0]; continue
        m=re.match(r'^[0-9a-f]+ <(.+)>:',l)
        if m: cur=leaf+m[1]; fn[cur]=[0,set(),False,set()]; reg={}; tab={}; acc={}; big=False; continue
        if not cur: continue
        m=re.search(r'\bpush\s+\{(.*)\}',l)
        if m:
            for q in m[1].split(','):
                q=q.strip()
                if '-' in q: a,b=q.split('-'); fn[cur][0]+=4*(int(b[1:])-int(a[1:])+1)
                else: fn[cur][0]+=4
        m=re.search(r'\bsub\s+sp,\s*(?:sp,\s*)?#(0x[0-9a-f]+|\d+)',l)
        if m: fn[cur][0]+=int(m[1],0)
        m=re.search(r'\bldr\s+(r\d+|r1[0-2]),\s*\[pc,\s*#(0x[0-9a-f]+|\d+)\]',l)
        ad=re.match(r'^\s*([0-9a-f]+):',l)
        if m and ad:
            t=((int(ad[1],16)+4)&~3)+int(m[2],0)
            if (sec,t) in words and (sec,t+2) in words: reg[m[1]]=words[sec,t]|words[sec,t+2]<<16
        m=re.search(r'\badd\s+sp,\s*(?:sp,\s*)?(r\d+)',l)
        if m:
            v=reg.get(m[1])
            if v is None: fn[cur][2]=not big    # after a big frame: its release
            elif v>>31: fn[cur][0]+=(1<<32)-v; big=True
        m=re.search(r'\bb(?:l|\.n|\.w)?\s+(?:0x)?([0-9a-f]+) <',l)
        if m: fn[cur][1]|=to(int(m[1],16))-{cur}
        m=re.search(r'\bldr\s+(r\d+),\s*\[r\d+,\s*#(0x[0-9a-f]+|\d+)\]',l)
        if m:
            y=re.search(r'\[(r\d+)',l)[1]; tab[m[1]]=acc.get(y,0)+int(m[2],0); acc.pop(m[1],None)
        m=re.search(r'\badds\s+(r\d+),\s*#(0x[0-9a-f]+|\d+)',l)
        if m: acc[m[1]]=acc.get(m[1],0)+int(m[2],0)
        m=re.search(r'\bmovs?\s+(r\d+),\s*(\S+)',l)
        if m: acc[m[1]]=int(m[2][1:],0) if m[2][0]=='#' else acc.get(m[2],0)
        m=re.search(r'\blsls\s+(r\d+),\s*(r\d+),\s*#(0x[0-9a-f]+|\d+)',l)
        if m: acc[m[1]]=acc.get(m[2],0)<<int(m[3],0)
        m=re.search(r'\bldr\s+(r\d+),\s*\[(r\d+),\s*(r\d+)\]',l)
        if m: tab[m[1]]=acc.get(m[2],0)+acc.get(m[3],0); acc.pop(m[1],None)
        m=re.search(r'\bblx\s+(r\d+)',l)
        if m: fn[cur][3].add({GET_KEY:'key',K10_APRS:'aprs',APRS_CTL:'ctl'}.get(tab.get(m[1]),'other'))
    for v in fn.values():               # the root calls a function of a leaf
        v[1]={y for x in v[1] for y in ([x] if x in fn else [z for z in fn if z.startswith('.leaf') and z.split(':',1)[1]==x] or [x])}
    return fn
def depth(fn,f,ban=(),s=()):
    if f not in fn or f in s or any(b in f + '.' for b in ban): return (0,())
    b=(0,())
    for c in fn[f][1]: b=max(b,depth(fn,c,ban,s+(f,)))
    return (fn[f][0]+b[0],(f,)+b[1])


def at_service(fn, f, what, s=()):
    """deepest place in f that calls through the service table"""
    if f not in fn or f in s:
        return -99999
    b = 0 if what in fn[f][3] else -99999
    for c in fn[f][1]:
        b = max(b, at_service(fn, c, what, s + (f,)))
    return fn[f][0] + b


def front(fn, target):
    memo = {}
    def go(f, s):
        if f == target: return fn[f][0]
        if f not in fn or f in s: return -99999
        if f in memo: return memo[f]
        b = max([go(c, s + (f,)) for c in fn[f][1]] or [-99999])
        memo[f] = fn[f][0] + b
        return memo[f]
    return go('main', ())


elf = ROOT + '/build/K10/f4hwn.k10.elf'
k = load(elf)
sym = {}
for l in subprocess.run([OD, '-t', elf], capture_output=True, text=True).stdout.split('\n'):
    p = l.split()
    if p and p[-1] in ('_app_lent', '_app_lent_audio', '_app_lent_idle', '_estack', '__bss_end__'):
        sym[p[-1]] = int(p[0], 16)
have = sym['_estack'] - sym['_app_lent']
fr = front(k, 'APP_LaunchOverlay')
key = max(depth(k, f, NOT_IN_APP)[0] for f in k if f.startswith('app_get_key.lto_priv.0'))    # .1 is the Apps menu's
# under Sat and SW Radio the phone also tunes; its reload waits for the end
PHONE = tuple(b for b in NOT_IN_APP if b not in ('LiveTune', 'RADIO_', 'SiRemote', 'SiStop')) + ('K10_Reload', 'InitEEPROM')
key_phone = max(depth(k, f, PHONE)[0] for f in k if f.startswith('app_get_key.lto_priv.0'))
aprs = max(depth(k, f)[0] for f in k if f.startswith('K10_APRS_AppService'))
ctl = max(depth(k, f)[0] for f in k if f.startswith('K10_APRS_Ctl'))
print(f'stack {have} B, before the app {fr}, get_key {key} (Sat, SW Radio {key_phone}), APRS {aprs}, aprs_ctl {ctl}, interrupts {IRQ}')
bad = 0
rows = []
for e in glob.glob(ROOT + '/App/apps/*/*.elf'):
    a = load(e)
    if os.path.basename(e) == 'aprs.elf':       # app_main and its helpers call the leaves by their table
        lv = {f for f in a if f.startswith('.leaf')}
        for f in a:
            if f not in lv and f in {'app_main'} | set(depth(a, 'app_main')[1]) | a['app_main'][1]:
                a[f][1].update(x for x in lv if x.split(':')[1] in ('enter', 'step', 'leave', 'service', 'boot', 'send_ack', 'aprs_modem_send'))
    own = max(depth(a, f)[0] for f in a)
    need = fr + IRQ + max([own] + [at_service(a, f, w) + n for f in a for w, n in (('key', key), ('aprs', aprs), ('ctl', ctl), ('other', OTHER))])
    src = ''.join(open(c).read() for c in glob.glob(os.path.dirname(e) + '/*.c'))
    if 'APP_APRS_POLL' in src:                  # the demodulator, not the phone's audio
        need += 170 + sym['_app_lent_audio'] - sym['_app_lent']
    elif re.search(r'k10_tune\(|APP_K10_SI', src) and 'passTake' not in src:      # it leaves the APP_LENT buffers to the audio, whose interrupt nests too
        need += 170 + max(0, own + key_phone - (need - fr - IRQ)) + sym['_app_lent_idle'] - sym['_app_lent']
    odd = any(v[2] for v in a.values())
    rows.append((have - need, os.path.basename(e)[:-4], own, need, odd))
for left, name, own, need, odd in sorted(rows):
    bad += left < 0 or odd
    print(f"{'FAIL' if left < 0 else '  ? ' if odd else '  ok'} {name:12} own {own:5}  needs {need:5}  left {left:5}")
print(len(rows), 'apps,', bad, 'do not fit or could not be read')
sys.exit(bool(bad))
