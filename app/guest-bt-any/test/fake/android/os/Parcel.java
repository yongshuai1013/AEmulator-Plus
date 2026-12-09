package android.os;
import java.util.*;
/** Type-tagged parcel: a reader that disagrees with the writer fails loudly. */
public final class Parcel {
    private final List<Object[]> items = new ArrayList<>(); private int pos;
    public static Parcel obtain() { return new Parcel(); }
    public void recycle() {}
    public void setDataPosition(int p) { pos = p; }
    private void put(String tag, Object v) { items.add(new Object[]{tag, v}); }
    private Object take(String tag) {
        if (pos >= items.size()) throw new IllegalStateException("read past end: wanted " + tag);
        Object[] it = items.get(pos++);
        if (!it[0].equals(tag)) throw new IllegalStateException("type mismatch at item " + (pos-1) + ": wrote " + it[0] + ", read " + tag);
        return it[1];
    }
    public boolean fullyRead() { return pos == items.size(); }
    public void writeInt(int v) { put("int", v); } public int readInt() { return (Integer) take("int"); }
    public void writeLong(long v) { put("long", v); } public long readLong() { return (Long) take("long"); }
    public void writeByte(byte v) { put("int", (int) v); } public byte readByte() { return (byte)(int)(Integer) take("int"); }
    public void writeFloat(float v) { put("float", v); } public float readFloat() { return (Float) take("float"); }
    public void writeDouble(double v) { put("double", v); } public double readDouble() { return (Double) take("double"); }
    public void writeString(String v) { put("string", v); } public String readString() { return (String) take("string"); }
    public void writeByteArray(byte[] v) { put("bytes", v); } public byte[] createByteArray() { return (byte[]) take("bytes"); }
    public void writeIntArray(int[] v) { put("ints", v); } public int[] createIntArray() { return (int[]) take("ints"); }
    public void writeStringArray(String[] v) { put("strings", v); } public String[] createStringArray() { return (String[]) take("strings"); }
    public void writeStringList(List<String> v) { put("stringlist", v); } @SuppressWarnings("unchecked") public ArrayList<String> createStringArrayList() { List<String> l = (List<String>) take("stringlist"); return l == null ? null : new ArrayList<>(l); }
    public void writeStrongBinder(IBinder b) { put("binder", b); } public IBinder readStrongBinder() { return (IBinder) take("binder"); }
    public void writeInterfaceToken(String d) { put("token", d); }
    public void enforceInterface(String d) { String w = (String) take("token"); if (!d.equals(w)) throw new SecurityException("Binder invocation to an incorrect interface: " + w); }
    public void writeNoException() { put("exc", 0); }
    public void writeException(Exception e) { put("exc", 1); put("string", e.toString()); }
    public void readException() { int c = (Integer) take("exc"); if (c != 0) throw new RuntimeException("remote exception: " + take("string")); }
    public <T extends Parcelable> void writeTypedArray(T[] v, int flags) {
        if (v == null) { writeInt(-1); return; } writeInt(v.length);
        for (T t : v) { if (t == null) writeInt(0); else { writeInt(1); t.writeToParcel(this, flags); } } }
    public <T> T[] createTypedArray(Parcelable.Creator<T> c) {
        int n = readInt(); if (n < 0) return null; T[] out = c.newArray(n);
        for (int i = 0; i < n; i++) out[i] = readInt() != 0 ? c.createFromParcel(this) : null; return out; }
    public <T extends Parcelable> void writeTypedList(List<T> v) {
        if (v == null) { writeInt(-1); return; } writeInt(v.size());
        for (T t : v) { if (t == null) writeInt(0); else { writeInt(1); t.writeToParcel(this, 0); } } }
    public <T> ArrayList<T> createTypedArrayList(Parcelable.Creator<T> c) {
        int n = readInt(); if (n < 0) return null; ArrayList<T> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(readInt() != 0 ? c.createFromParcel(this) : null); return out; }
}
