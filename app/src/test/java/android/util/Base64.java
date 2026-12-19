package android.util;

/** Working stand-in, so unit tests can encrypt and decrypt with the real NIP-44 code. */
public class Base64 {
    public static final int DEFAULT = 0;
    public static final int NO_PADDING = 1;
    public static final int NO_WRAP = 2;
    public static final int URL_SAFE = 8;

    public static String encodeToString(byte[] b, int flags) {
        java.util.Base64.Encoder e = (flags & URL_SAFE) != 0
            ? java.util.Base64.getUrlEncoder() : java.util.Base64.getEncoder();
        return ((flags & NO_PADDING) != 0 ? e.withoutPadding() : e).encodeToString(b);
    }

    public static byte[] decode(String s, int flags) {
        return ((flags & URL_SAFE) != 0
            ? java.util.Base64.getUrlDecoder() : java.util.Base64.getMimeDecoder()).decode(s);
    }
}
