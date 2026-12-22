package androidx.security.crypto;

import android.content.Context;

/** Test stand-in: the unit suite has no Android keystore. */
public final class MasterKey {
    public enum KeyScheme { AES256_GCM }

    public static final class Builder {
        public Builder(Context context) {}
        public Builder setKeyScheme(KeyScheme scheme) { return this; }
        public MasterKey build() { return new MasterKey(); }
    }
}
