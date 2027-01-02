package android.net;

import java.io.File;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** Working stand-in for the parts the video library uses, so unit tests can run its clip store. */
public class Uri implements Comparable<Uri> {
    public static final Uri EMPTY = new Uri("");

    private final String text;

    private Uri(String text) { this.text = text; }

    public static Uri parse(String text) {
        if (text == null) throw new NullPointerException("uriString");
        return new Uri(text);
    }
    public static Uri fromFile(File file) { return new Uri("file://" + encode(file.getAbsolutePath(), "/")); }

    public static String encode(String s) { return encode(s, null); }
    public static String encode(String s, String allow) {
        if (s == null) return null;
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            boolean plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || "_-!.~'()*".indexOf(c) >= 0 || (c < 0x80 && allow != null && allow.indexOf(c) >= 0);
            if (plain) out.append(c); else out.append(String.format("%%%02X", b & 0xff));
        }
        return out.toString();
    }
    public static String decode(String s) {
        return s == null ? null : URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    public String getScheme() { return URI.create(text).getScheme(); }
    public String getHost() { return URI.create(text).getHost(); }
    public String getPath() { return URI.create(text).getPath(); }
    public String getQuery() { return URI.create(text).getQuery(); }
    public String getFragment() { return URI.create(text).getFragment(); }

    @Override public String toString() { return text; }
    @Override public boolean equals(Object other) { return other instanceof Uri && ((Uri) other).text.equals(text); }
    @Override public int hashCode() { return text.hashCode(); }
    @Override public int compareTo(Uri other) { return text.compareTo(other.text); }
}
