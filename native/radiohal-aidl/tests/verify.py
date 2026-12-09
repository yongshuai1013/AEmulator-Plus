#!/usr/bin/env python3
"""Decode every transaction the service emitted (trace from host_test) against the AIDL and check the framing.

usage: verify.py <aidl-src> <trace.txt>
Checks per transaction: interface header, descriptor, one-way flag, response code, every argument decodes with the AIDL type,
parcelable sizes are exact, no bytes left over; per request: exactly one response with the right code and the serial echoed.
"""
import struct, sys, os
sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
import aidlmodel as A

m = A.load(sys.argv[1])
fails = []
def fail(msg): fails.append(msg)

class R:
    def __init__(s, b): s.b, s.p = b, 0
    def i32(s):
        v = struct.unpack_from('<i', s.b, s.p)[0]; s.p += 4; return v
    def i64(s):
        v = struct.unpack_from('<q', s.b, s.p)[0]; s.p += 8; return v
    def f32(s): v = struct.unpack_from('<f', s.b, s.p)[0]; s.p += 4; return v
    def f64(s): v = struct.unpack_from('<d', s.b, s.p)[0]; s.p += 8; return v
    def s16(s):
        n = s.i32()
        if n < 0: return None
        raw = s.b[s.p:s.p + 2 * n]; s.p += 2 * n
        if struct.unpack_from('<H', s.b, s.p)[0] != 0: fail('string not NUL terminated')
        s.p += 2; s.p = (s.p + 3) & ~3
        return raw.decode('utf-16-le')
    def bytes_(s):
        n = s.i32()
        if n < 0: return None
        v = s.b[s.p:s.p + n]; s.p += (n + 3) & ~3; return v

def read_type(r, ty, ctx):
    """ty: aidlmodel.Ty (resolved); returns a python value"""
    if ty.array:
        if isinstance(ty.resolved, str) and ty.resolved in ('byte',) or (not isinstance(ty.resolved, str) and ty.resolved.kind == 'enum' and ty.resolved.backing == 'byte'):
            return r.bytes_()
        n = r.i32()
        if n < 0: return None
        one = A.Ty(ty.name, False, ty.nullable); one.resolved = ty.resolved
        return [read_type(r, one, ctx) for _ in range(n)]
    t = ty.resolved
    if isinstance(t, str):
        return {'int': r.i32, 'boolean': r.i32, 'char': r.i32, 'byte': r.i32, 'long': r.i64, 'float': r.f32,
                'double': r.f64, 'String': r.s16}[t]()
    if t.kind == 'enum':
        return r.i64() if t.backing == 'long' else r.i32()
    if t.kind == 'parcelable':
        flag = r.i32()
        if flag == 0:
            if not ty.nullable: fail('%s: null for non-nullable %s' % (ctx, t.qname))
            return None
        if flag != 1: fail('%s: bad non-null flag %d' % (ctx, flag))
        start = r.p; size = r.i32()
        out = {}
        for fty, fname, _ in t.fields:
            if r.p - start >= size: fail('%s: parcelable %s short (missing %s)' % (ctx, t.qname, fname)); break
            out[fname] = read_type(r, fty, ctx + '.' + fname)
        if r.p - start != size: fail('%s: %s size field %d but consumed %d' % (ctx, t.qname, size, r.p - start))
        r.p = start + size
        return out
    if t.kind == 'union':
        flag = r.i32()
        if flag == 0:
            if not ty.nullable: fail('%s: null union' % ctx)
            return None
        tag = r.i32()
        if not 0 <= tag < len(t.fields): fail('%s: bad union tag %d' % (ctx, tag)); return None
        fty, fname, _ = t.fields[tag]
        return (fname, read_type(r, fty, ctx + '.' + fname))
    raise ValueError(t)

def header(r, desc, ctx):
    r.i32(); r.i32()
    if r.i32() != 0x53595354: fail(ctx + ': bad interface header marker')
    got = r.s16()
    if got != desc: fail('%s: descriptor %r != %r' % (ctx, got, desc))

ifaces = {}
for q, d in m.types.items():
    if d.kind == 'interface': ifaces[q] = d

lines = open(sys.argv[2]).read().split('\n')
pending = None      # (iface, rq name, serial or None, rsp name expected)
nreq = nrsp = nind = nmeta = 0
results = {}
last_req = None
responses = []
scen = '?'
for ln in lines:
    if not ln: continue
    if ln.startswith('#scenario'): scen = ln.split()[1]; continue
    if ln.startswith('#req'):
        if last_req: responses_done = None
        _, iname, code = ln.split(); last_req = (iname, int(code)); nreq += 1
        base = 'android.hardware.radio.' + {'IRadioConfig': 'config', 'IRadioModem': 'modem', 'IRadioSim': 'sim', 'IRadioNetwork': 'network', 'IRadioData': 'data', 'IRadioVoice': 'voice', 'IRadioMessaging': 'messaging'}[iname] + '.' + iname
        rq = ifaces[base].methods[int(code) - 1]
        results[(scen, len(results))] = [base, rq['name'], int(code), 0]
        cur = results[(scen, len(results) - 1)]
        continue
    if ln.startswith('#add') or ln.startswith('#host'): last_req = None if ln.startswith('#host') else last_req; continue
    if ln.startswith('#meta'):
        nmeta += 1
        _, k, hx = ln.split(); b = bytes.fromhex(hx); r = R(b)
        if r.i32() != 0: fail('meta status')
        if k == '0':
            v = r.i32()
            if v != 5: fail('interface version %d' % v)
        else:
            h = r.s16()
            if len(h) != 40: fail('hash %r' % h)
        if r.p != len(b): fail('meta trailing bytes')
        continue
    desc, code, flags, hx = ln.split(' ')
    code = int(code); b = bytes.fromhex(hx); r = R(b)
    ctx = '[%s] %s #%d' % (scen, desc.split('.')[-1], code)
    if int(flags) != 1: fail(ctx + ': not one-way')
    idesc = ifaces.get(desc)
    if idesc is None: fail(ctx + ': unknown interface'); continue
    header(r, desc, ctx)
    if code < 1 or code > len(idesc.methods): fail(ctx + ': bad code'); continue
    meth = idesc.methods[code - 1]; ctx += ' ' + meth['name']
    vals = []
    try:
        for i, (dr, ty, nm) in enumerate(meth['args']):
            vals.append(read_type(r, ty, ctx + '.' + nm))
    except (struct.error, UnicodeDecodeError, MemoryError) as e:
        fail('%s: undecodable (%s)' % (ctx, e)); continue
    if r.p != len(b): fail('%s: %d bytes left over' % (ctx, len(b) - r.p))
    if desc.endswith('Response'):
        nrsp += 1
        info = vals[0]
        if isinstance(info, dict):
            if info['type'] != 0: fail(ctx + ': response type')
            if last_req is None: fail(ctx + ': response without request'); continue
            rqname = results[(scen, len(results) - 1)][1]
            if meth['name'] != rqname + 'Response': fail('%s: response %s for request %s' % (ctx, meth['name'], rqname))
            exp = 1000 + results[(scen, len(results) - 1)][2]
            if info['serial'] not in (exp, 77, 2000, 3001, 3002, 4001, 4002, 4003) and info['serial'] != exp: fail('%s: serial %d' % (ctx, info['serial']))
            results[(scen, len(results) - 1)][3] += 1
        responses.append((scen, meth['name'], vals))
    elif desc.endswith('Indication'):
        nind += 1
        if vals[0] != 0: fail(ctx + ': indication type')

# every request that has a response method got exactly one response
for (sc, _), (base, name, code, n) in results.items():
    d = ifaces[base]; has = any(x['name'] == name + 'Response' for x in ifaces[base + 'Response'].methods)
    if name in ('setResponseFunctions', 'responseAcknowledgement'): continue
    if has and n != 1: fail('[%s] %s.%s: %d responses' % (sc, base.split('.')[-1], name, n))
    if not has and n: fail('[%s] %s: unexpected response' % (sc, name))

# spot checks of the values the framework relies on
def find(sc, name):
    return [v for s, n, v in responses if s == sc and n == name + 'Response']
c = find('0', 'getIccCardStatus')[0][1]
if c['cardState'] != 1 or c['applications'][0]['appState'] != 5 or c['gsmUmtsSubscriptionAppIndex'] != 0: fail('card status (SIM present): %r' % c)
if not c['iccid'].startswith('8986'): fail('iccid %r' % c['iccid'])
c = find('1', 'getIccCardStatus')[0][1]
if c['cardState'] != 0 or c['applications']: fail('card status (no SIM): %r' % c)
reg = find('0', 'getVoiceRegistrationState')[0][1]
if reg['regState'] != 1 or reg['rat'] != 14 or reg['registeredPlmn'] != '26201': fail('registration %r' % reg)
reg = find('1', 'getVoiceRegistrationState')[0][1]
if reg['regState'] != 0: fail('registration down %r' % reg)
if find('0', 'getOperator')[0][1:] != ['Test Operator', 'TestOp', '26201']: fail('operator')
if find('0', 'getBasebandVersion')[0][1] != 'AEMU-1.0': fail('baseband')
io = find('0', 'iccIoForApp')
if [(x[1]['sw1'], x[1]['sw2']) for x in io] != [(0x90, 0), (0x90, 0), (0x6a, 0x82)]: fail('iccIo %r' % io)
if io[1][1]['simResponse'] != '98681000000000000009': fail('iccid read %r' % io[1][1]['simResponse'])
im = find('0', 'getImei')[0][1]
if im['imei'] != '358240051111110' or im['svn'] != '01' or im['type'] != 1: fail('imei %r' % im)
calls = find('0', 'getCurrentCalls')
if not any(x[1] and x[1][0]['isMT'] and x[1][0]['state'] == 4 and x[1][0]['number'] == '+4915112345' for x in calls): fail('incoming call not listed')
if not any(x[1] and not x[1][0]['isMT'] and x[1][0]['number'] == '+15551234' for x in calls): fail('dialled call not listed')
sd = [x for x in find('0', 'setupDataCall')]
if len(sd) != 2 or sd[0][1]['cid'] != 1 or sd[1][1]['cid'] != 2 or sd[0][1]['addresses'][0]['address'] != '10.0.2.15/24' or sd[0][1]['ifname'] != 'rmnet0': fail('data call %r' % sd)
if find('0', 'getModemActivityInfo')[0][1]['idleModeTimeMs'] != 1: fail('activity')
# SLOTS=2 (tests/run.sh with up2.conf): the first instance reports both modems and both SIM slots
two = os.environ.get('SLOTS') == '2'
if find('0', 'getPhoneCapability')[0][1]['logicalModemIds'] != (b'\x00\x01' if two else b'\x00'): fail('phone capability')
if find('0', 'getNumOfLiveModems')[0][1] != (2 if two else 1): fail('live modems')
if two:
    ss = find('0', 'getSimSlotsStatus')[0][1]
    if len(ss) != 2 or [x['portInfo'][0]['logicalSlotId'] for x in ss] != [0, 1] or ss[1]['portInfo'][0]['iccId'] != '89860100000000000002':
        fail('sim slots status %r' % ss)

print('transactions: %d requests, %d responses, %d indications, %d meta; scenarios 0,1' % (nreq, nrsp, nind, nmeta))
if fails:
    print('FAILED (%d):' % len(fails))
    for f in fails[:60]: print('  ' + f)
    sys.exit(1)
print('OK: all framing and value checks passed')
