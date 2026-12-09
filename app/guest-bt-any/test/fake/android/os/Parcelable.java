package android.os;
public interface Parcelable {
    int PARCELABLE_WRITE_RETURN_VALUE = 1;
    interface Creator<T> { T createFromParcel(Parcel p); T[] newArray(int n); }
    int describeContents();
    void writeToParcel(Parcel dest, int flags);
}
