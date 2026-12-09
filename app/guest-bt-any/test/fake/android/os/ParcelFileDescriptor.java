package android.os;
public class ParcelFileDescriptor implements Parcelable {
    public final int id; public ParcelFileDescriptor(int id) { this.id = id; }
    public int describeContents() { return 0; } public void writeToParcel(Parcel p, int f) { p.writeInt(id); }
    public static final Parcelable.Creator<ParcelFileDescriptor> CREATOR = new Parcelable.Creator<ParcelFileDescriptor>() {
        public ParcelFileDescriptor createFromParcel(Parcel p) { return new ParcelFileDescriptor(p.readInt()); }
        public ParcelFileDescriptor[] newArray(int n) { return new ParcelFileDescriptor[n]; } };
}
