package android.bluetooth;
import android.os.*;
public class BluetoothDevice implements Parcelable {
    private final String address; public BluetoothDevice(String a) { address = a; } public String getAddress() { return address; }
    public int describeContents() { return 0; } public void writeToParcel(Parcel p, int f) { p.writeString(address); }
    public static final Parcelable.Creator<BluetoothDevice> CREATOR = new Parcelable.Creator<BluetoothDevice>() {
        public BluetoothDevice createFromParcel(Parcel p) { return new BluetoothDevice(p.readString()); }
        public BluetoothDevice[] newArray(int n) { return new BluetoothDevice[n]; } };
}
