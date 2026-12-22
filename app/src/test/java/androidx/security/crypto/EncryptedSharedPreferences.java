package androidx.security.crypto;

import android.content.Context;
import android.content.SharedPreferences;

/** Test stand-in: hands back the context's own preferences, so a test's in-memory file is used. */
public final class EncryptedSharedPreferences {
    private EncryptedSharedPreferences() {}

    public enum PrefKeyEncryptionScheme { AES256_SIV }
    public enum PrefValueEncryptionScheme { AES256_GCM }

    public static SharedPreferences create(
        Context context, String fileName, MasterKey key,
        PrefKeyEncryptionScheme keyScheme, PrefValueEncryptionScheme valueScheme
    ) {
        return context.getSharedPreferences(fileName, Context.MODE_PRIVATE);
    }
}
