package dev.gluon.opt.net;

import dev.gluon.opt.nativeapi.GluonNative;

import javax.crypto.Cipher;
import java.lang.ref.Cleaner;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Side-table mapping freshly created JCE {@link Cipher} instances to their
 * raw AES-128 key/IV so {@code CipherBaseMixin} can attach a native Rust
 * {@code AES-128-CFB8} (AES-NI) cipher handle without altering vanilla signatures.
 */
public final class GluonCipherRegistry {
    public record KeyIv(byte[] key, byte[] iv) {}

    private static final Cleaner CLEANER = Cleaner.create();
    private static final Map<Cipher, KeyIv> PENDING = new WeakHashMap<>();

    private GluonCipherRegistry() {}

    public static void register(Cipher cipher, byte[] key, byte[] iv) {
        if (cipher == null || key == null || key.length != 16 || iv == null || iv.length != 16) {
            return;
        }
        synchronized (PENDING) {
            PENDING.put(cipher, new KeyIv(key.clone(), iv.clone()));
        }
    }

    public static KeyIv take(Cipher cipher) {
        if (cipher == null) {
            return null;
        }
        synchronized (PENDING) {
            return PENDING.remove(cipher);
        }
    }

    public static void trackCleanup(Object owner, GluonNative api, long handle) {
        if (owner == null || api == null || handle == 0L) {
            return;
        }
        CLEANER.register(owner, () -> api.destroyCipher(handle));
    }
}
