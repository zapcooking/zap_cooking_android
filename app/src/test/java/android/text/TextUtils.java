package android.text;

/** Working stand-in, so unit tests can run the video library's clip store. */
public class TextUtils {
    private TextUtils() {}
    public static boolean isEmpty(CharSequence s) { return s == null || s.length() == 0; }
    public static boolean equals(CharSequence a, CharSequence b) {
        return a == b || (a != null && b != null && a.toString().equals(b.toString()));
    }
}
