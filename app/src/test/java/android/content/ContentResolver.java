package android.content;

import android.net.Uri;
import java.io.InputStream;

/** Can be subclassed, unlike the real one's reading methods, so unit tests can hand over a file. */
public abstract class ContentResolver {
    public ContentResolver(Context context) {
    }

    public String getType(Uri uri) {
        return null;
    }

    public InputStream openInputStream(Uri uri) {
        return null;
    }
}
