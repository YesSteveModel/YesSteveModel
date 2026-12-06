package com.elfmcys.ysm.testutil;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.Random;
import java.util.zip.DeflaterOutputStream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Reproduces the historical per-member envelopes with deterministic fixture keys. */
public final class LegacyRawBundleFixture {
    private LegacyRawBundleFixture() {}

    public static byte[] write(int version, Map<String, byte[]> members) throws GeneralSecurityException, IOException {
        if (version != 1 && version != 2)
            throw new IllegalArgumentException("Unsupported raw fixture version: " + version);

        var md5 = MessageDigest.getInstance("MD5");
        var body = new ByteArrayOutputStream();
        var key = new byte[16];
        var iv = new byte[16];
        var random = new Random(0x59534750);
        try (var records = new DataOutputStream(body)) {
            for (var entry : members.entrySet()) {
                random.nextBytes(key);
                random.nextBytes(iv);
                var name = entry.getKey().getBytes(StandardCharsets.UTF_8);
                if (version == 2) {
                    name = Base64.getEncoder().encode(name);
                }
                var compressed = new ByteArrayOutputStream();
                try (var zlib = new DeflaterOutputStream(compressed)) {
                    zlib.write(entry.getValue());
                }
                var ciphertext = encrypt(key, iv, compressed.toByteArray());
                records.writeInt(name.length);
                records.write(name);
                records.writeInt(ciphertext.length);
                if (version == 2) {
                    var seed = ByteBuffer.wrap(md5.digest(ciphertext)).getLong(8);
                    var wrappingKey = new byte[16];
                    new Random(seed).nextBytes(wrappingKey);
                    var wrapped = encrypt(wrappingKey, iv, key);
                    records.writeInt(wrapped.length);
                    records.write(wrapped);
                } else {
                    records.write(key);
                }
                records.write(iv);
                records.write(ciphertext);
            }
        }
        var file = new ByteArrayOutputStream();
        try (var archive = new DataOutputStream(file)) {
            archive.writeBytes("YSGP");
            archive.writeInt(version);
            archive.write(md5.digest(body.toByteArray()));
            body.writeTo(archive);
        }
        return file.toByteArray();
    }

    private static byte[] encrypt(byte[] key, byte[] iv, byte[] input) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(input);
    }
}
