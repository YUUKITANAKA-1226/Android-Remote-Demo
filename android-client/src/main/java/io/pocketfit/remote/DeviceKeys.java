package io.pocketfit.remote;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Locale;

final class DeviceKeys {
    private final PrivateKey privateKey;
    private final String publicKey;
    private final String keyId;

    private DeviceKeys(KeyStore.PrivateKeyEntry entry) throws GeneralSecurityException {
        privateKey = entry.getPrivateKey();
        byte[] encoded = entry.getCertificate().getPublicKey().getEncoded();
        publicKey = Base64.encodeToString(encoded, Base64.NO_WRAP);
        keyId = toHexUpper(MessageDigest.getInstance("SHA-256").digest(encoded));
    }

    static DeviceKeys open(String fingerprint, boolean create) throws IOException, GeneralSecurityException {
        String alias = "pocketfit-stream-" + fingerprint.toLowerCase(Locale.ROOT);
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(alias) && create) {
            var generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build());
            generator.generateKeyPair();
        }
        var entry = store.getEntry(alias, null);
        return entry instanceof KeyStore.PrivateKeyEntry key ? new DeviceKeys(key) : null;
    }

    String publicKey() { return publicKey; }
    String keyId() { return keyId; }

    byte[] sign(byte[] challenge) throws GeneralSecurityException {
        var signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(privateKey);
        signature.update(challenge);
        return signature.sign();
    }

    static String toHexUpper(byte[] bytes) {
        var builder = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) builder.append(String.format(Locale.US, "%02X", b & 0xFF));
        return builder.toString();
    }
}
