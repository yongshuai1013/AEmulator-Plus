import os,re,subprocess,sys,shutil,glob,urllib.request
AOSP=os.environ.get('AOSP_DIR','aosp')   # directory with one folder per tag holding IBluetooth*.aidl (see README.md); B='https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base'
REAL=['IBluetooth','IBluetoothManager','IBluetoothCallback','IBluetoothStateChangeCallback','IBluetoothManagerCallback']
HAVE={'android.bluetooth.BluetoothDevice':'parc','android.os.ParcelUuid':'parc','android.os.ParcelFileDescriptor':'parc'}
def run(tag,out):
    src=f'{AOSP}/{tag}'; d=f'{out}/{tag}'
    shutil.rmtree(d,ignore_errors=True); os.makedirs(f'{d}/aidl'); os.makedirs(f'{d}/gen'); os.makedirs(f'{d}/fakesrc')
    def put(pkg,name,text):
        p=f'{d}/aidl/{pkg.replace(".","/")}'; os.makedirs(p,exist_ok=True); open(f'{p}/{name}.aidl','w').write(text)
    def fake_parcelable(pkg,name):
        p=f'{d}/fakesrc/{pkg.replace(".","/")}'; os.makedirs(p,exist_ok=True)
        open(f'{p}/{name}.java','w').write(f'''package {pkg}; import android.os.*;
public class {name} implements Parcelable {{ public {name}() {{}} public int describeContents() {{ return 0; }} public void writeToParcel(Parcel p, int f) {{ p.writeInt(7); }}
 public static final Parcelable.Creator<{name}> CREATOR = new Parcelable.Creator<{name}>() {{ public {name} createFromParcel(Parcel p) {{ p.readInt(); return new {name}(); }} public {name}[] newArray(int n) {{ return new {name}[n]; }} }}; }}''')
    real=[]
    imports=set()
    for n in REAL:
        f=f'{src}/{n}.aidl'
        if not os.path.exists(f) or os.path.getsize(f)<200: continue
        t=open(f).read()
        # modern aidl wants a direction on every non-primitive; the old compiler assumed "in"
        t=re.sub(r'\bin (int|boolean|long)\b',r'\1',t)
        t=re.sub(r'\(\s*IBinder b\b','(in IBinder b',t); t=re.sub(r',\s*IBinder b\b',', in IBinder b',t)
        t=re.sub(r'\((\s*)(IBluetooth\w+) (\w+)\)',lambda m:f'({m.group(1)}in {m.group(2)} {m.group(3)})',t)
        t=re.sub(r',\s*(IBluetooth\w+) (\w+)',lambda m:f', in {m.group(1)} {m.group(2)}',t)
        t=re.sub(r'(?<=[(,])(\s*)((?:int|String|byte)\[\]) (\w+)',lambda m:f'{m.group(1)}in {m.group(2)} {m.group(3)}',t)
        put('android.bluetooth',n,t); real.append(n)
        imports|=set(re.findall(r'^import\s+([\w\.]+);',t,re.M))
    done=set(real)
    for imp in sorted(imports):
        pkg,name=imp.rsplit('.',1)
        if name in done: continue
        if imp in HAVE: put(pkg,name,f'package {pkg};\nparcelable {name};\n'); continue
        if name.startswith('I') and name[1:2].isupper():   # an interface whose methods do not matter here
            put(pkg,name,f'package {pkg};\ninterface {name} {{ void aemuDummy(); }}\n'); done.add(name)
        else:
            put(pkg,name,f'package {pkg};\nparcelable {name};\n'); fake_parcelable(pkg,name)
    for n in real:
        r=subprocess.run(['aidl','-I',f'{d}/aidl','-o',f'{d}/gen',f'{d}/aidl/android/bluetooth/{n}.aidl'],capture_output=True,text=True)
        if r.returncode: print(tag,n,'AIDL ERROR',r.stderr[:400]); return False
    for f in glob.glob(f'{d}/aidl/**/*.aidl',recursive=True):
        n=os.path.basename(f)[:-5]
        if n in done and n not in real:
            r=subprocess.run(['aidl','-I',f'{d}/aidl','-o',f'{d}/gen',f],capture_output=True,text=True)
            if r.returncode: print(tag,n,'AIDL ERROR (stub)',r.stderr[:300]); return False
    return True
if __name__=='__main__':
    out=sys.argv[1]
    for tag in sys.argv[2:]: print(tag,'generated' if run(tag,out) else 'FAILED')
