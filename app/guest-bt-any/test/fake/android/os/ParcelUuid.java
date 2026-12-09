package android.os;
import java.util.UUID;
public class ParcelUuid implements Parcelable {
    private final UUID u; public ParcelUuid(UUID u) { this.u = u; } public UUID getUuid() { return u; }
    public int describeContents() { return 0; } public void writeToParcel(Parcel p, int f) { p.writeLong(u.getMostSignificantBits()); p.writeLong(u.getLeastSignificantBits()); }
    public static final Parcelable.Creator<ParcelUuid> CREATOR = new Parcelable.Creator<ParcelUuid>() {
        public ParcelUuid createFromParcel(Parcel p) { return new ParcelUuid(new UUID(p.readLong(), p.readLong())); }
        public ParcelUuid[] newArray(int n) { return new ParcelUuid[n]; } };
}
