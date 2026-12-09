package android.os;
public class Binder implements IBinder {
    private IInterface owner; private String descriptor;
    public void attachInterface(IInterface owner, String descriptor) { this.owner = owner; this.descriptor = descriptor; }
    public String getInterfaceDescriptor() { return descriptor; }
    public IInterface queryLocalInterface(String d) { return d.equals(descriptor) ? owner : null; }
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException { return false; }
    public final boolean transact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (data != null) data.setDataPosition(0);
        boolean r = onTransact(code, data, reply, flags);
        if (reply != null) reply.setDataPosition(0);
        return r;
    }
}
