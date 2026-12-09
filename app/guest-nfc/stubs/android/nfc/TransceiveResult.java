package android.nfc;

/** Compile-time stand-in for the hidden framework class (not packaged; the guest's own class is used at run time). */
public final class TransceiveResult implements android.os.Parcelable {
    public static final int RESULT_SUCCESS = 0, RESULT_FAILURE = 1, RESULT_TAGLOST = 2, RESULT_EXCEEDED_LENGTH = 3;
    public static final Creator<TransceiveResult> CREATOR = null;
    public TransceiveResult(int result, byte[] data) { }
    public int describeContents() { return 0; }
    public void writeToParcel(android.os.Parcel dest, int flags) { }
}
