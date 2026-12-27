package android.webkit;

/** Knows no types, so unit tests can upload a file. */
public class MimeTypeMap {
    public static MimeTypeMap getSingleton() {
        return new MimeTypeMap();
    }

    public String getExtensionFromMimeType(String mimeType) {
        return null;
    }

    public String getMimeTypeFromExtension(String extension) {
        return null;
    }
}
