import socket,struct,threading,sys,os,time
path=sys.argv[1]; logp=sys.argv[2]
try: os.unlink(path)
except: pass
srv=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM); srv.bind(path); srv.listen(8)
SB_MAGIC=0x4d390000
def log(s):
    open(logp,'a').write(s+'\n')
def rd(c,n):
    b=b''
    while len(b)<n:
        d=c.recv(n-len(b))
        if not d: raise EOFError
        b+=d
    return b
def serve(c):
    try:
        while True:
            h=rd(c,16); ln,typ,nfds,tid,fl=struct.unpack('<IHHII',h)
            body=rd(c,ln-16) if ln>16 else b''
            names={1:'HELLO',11:'WAIT',12:'UNWAIT',13:'BYE',2:'SET_CTX',3:'SET_MAX'}
            log('conn%d msg type=%d(%s) len=%d'%(c.fileno(),typ,names.get(typ,'?'),ln))
            if typ==1: c.sendall(struct.pack('<IHHII',16,64,0,1,SB_MAGIC))
            # WAIT: stay silent (no work to deliver)
    except Exception as e: log('conn closed %s'%e)
while True:
    c,_=srv.accept(); threading.Thread(target=serve,args=(c,),daemon=True).start()
