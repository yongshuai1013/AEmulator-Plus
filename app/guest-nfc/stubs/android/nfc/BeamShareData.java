package android.nfc;

/** Compile-time stand-in for the hidden framework class (not packaged). */
public final class BeamShareData implements android.os.Parcelable {
    public NdefMessage ndefMessage;
    public static final Creator<BeamShareData> CREATOR = null;
    public int describeContents() { return 0; }
    public void writeToParcel(android.os.Parcel dest, int flags) { }
}
