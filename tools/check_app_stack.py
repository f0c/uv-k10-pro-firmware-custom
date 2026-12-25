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
OTHER = 360     # the deepest other service (transmit end, APRS log, GPS position)
IRQ = 380       # USB, SysTick, USART3 and DMA nested, with the hardware frames
# reached by the phone's other commands only: uart.c does not run them under an app
NOT_IN_APP = ('PROTO_Tune', 'CalTx', 'StopTx', 'SiTune', 'SiRemote', 'SiStop', 'LiveTune',
              'CRASH_Save', 'SlotErase', 'SlotWrite', 'SlotRead', 'WriteBufferPhys.', 'ScheduleAprs', 'SETTINGS_', 'RADIO_')

def load(elf):
    L=subprocess.run([OD,'-d',elf],capture_output=True,text=True,check=True).stdout.split('\n'); fn={};cur=None;words={}
    # literal words
    rows=[]
    for l in L:
        m=re.match(r'^\s*([0-9a-f]+):\s+((?:[0-9a-f]{2,8} ?)+)\s*(.*)$',l)
        if m:
            a=int(m[1],16); h=m[2].split(); rows.append((a,h))
            for t in h:
                n=len(t)//2; v=int(t,16)
                if n==4: words[a]=v&0xffff; words[a+2]=v>>16
                elif n==2: words[a]=v
                a+=n
    reg={}
    for l in L:
        m=re.match(r'^[0-9a-f]+ <(.+)>:',l)
        if m: cur=m[1]; fn[cur]=[0,set(),False,set()]; reg={}; tab={}; continue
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
            if t in words and t+2 in words: reg[m[1]]=words[t]|words[t+2]<<16
        m=re.search(r'\badd\s+sp,\s*(?:sp,\s*)?(r\d+)',l)
        if m:
            v=reg.get(m[1])
            if v is None: fn[cur][2]=True
            elif v>>31: fn[cur][0]+=(1<<32)-v
        m=re.search(r'\bbl?\b.*<([^>+]+)>',l)
        if m and m[1]!=cur: fn[cur][1].add(m[1])
        m=re.search(r'\bldr\s+(r\d+),\s*\[r\d+,\s*#(0x[0-9a-f]+|\d+)\]',l)
        if m: tab[m[1]]=int(m[2],0)
        m=re.search(r'\bblx\s+(r\d+)',l)
        if m: fn[cur][3].add('key' if tab.get(m[1])==GET_KEY else 'other')
    return fn
def depth(fn,f,ban=(),s=()):
    if f not in fn or f in s or any(b in f + '.' for b in ban): return (0,())       # 'name.' = that very function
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
    if p and p[-1] in ('_app_lent', '_estack', '__bss_end__'):
        sym[p[-1]] = int(p[0], 16)
have = sym['_estack'] - sym['_app_lent']
fr = front(k, 'APP_LaunchOverlay')
key = max(depth(k, f, NOT_IN_APP)[0] for f in k if f.startswith('app_get_key.lto_priv.0'))    # .1 is the Apps menu's
# under Sat and SW Radio the phone also tunes; its reload waits for the end
PHONE = tuple(b for b in NOT_IN_APP if b not in ('LiveTune', 'RADIO_', 'SiRemote', 'SiStop')) + ('K10_Reload', 'InitEEPROM')
key_phone = max(depth(k, f, PHONE)[0] for f in k if f.startswith('app_get_key.lto_priv.0'))
print(f'stack {have} B, before the app {fr}, get_key {key} (Sat, SW Radio {key_phone}), interrupts {IRQ}')
bad = 0
rows = []
for e in glob.glob(ROOT + '/App/apps/*/*.elf'):
    a = load(e)
    own = max(depth(a, f)[0] for f in a)
    need = fr + IRQ + max([own] + [at_service(a, f, w) + n for f in a for w, n in (('key', key), ('other', OTHER))])
    if any(re.search(r'k10_tune\(|APP_K10_SI', open(c).read()) for c in glob.glob(os.path.dirname(e) + '/*.c')):      # it leaves the APP_LENT buffers to the audio, whose interrupt nests too
        need += 170 + max(0, own + key_phone - (need - fr - IRQ)) + sym['__bss_end__'] - sym['_app_lent']
    odd = any(v[2] for v in a.values())
    rows.append((have - need, os.path.basename(e)[:-4], own, need, odd))
for left, name, own, need, odd in sorted(rows):
    bad += left < 0 or odd
    print(f"{'FAIL' if left < 0 else '  ? ' if odd else '  ok'} {name:12} own {own:5}  needs {need:5}  left {left:5}")
print(len(rows), 'apps,', bad, 'do not fit or could not be read')
sys.exit(bool(bad))
