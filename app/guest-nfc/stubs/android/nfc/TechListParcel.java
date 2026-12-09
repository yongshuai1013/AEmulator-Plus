package android.nfc;

/** Compile-time stand-in for the hidden framework class (not packaged). */
public class TechListParcel implements android.os.Parcelable {
    public static final Creator<TechListParcel> CREATOR = null;
    public String[][] getTechLists() { return null; }
    public int describeContents() { return 0; }
    public void writeToParcel(android.os.Parcel dest, int flags) { }
}
