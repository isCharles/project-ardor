package com.projectardor.platform.model.llm.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ApiKeyCipher {

    private static final int IV_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final SecretKeySpec encryptionKey;
    private final SecureRandom secureRandom = new SecureRandom();

    public ApiKeyCipher(@Value("${app.security.api-key-encryption-key}") String base64Key) {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(base64Key);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("ARDOR_ENCRYPTION_KEY 必须是合法的 Base64", exception);
        }
        if (key.length != 32) {
            throw new IllegalStateException("ARDOR_ENCRYPTION_KEY 解码后必须正好为 32 字节");
        }
        boolean allSame = true;
        for (int index = 1; index < key.length; index++) {
            if (key[index] != key[0]) {
                allSame = false;
                break;
            }
        }
        if (allSame) {
            throw new IllegalStateException("ARDOR_ENCRYPTION_KEY 不能使用全零或重复字节的弱密钥");
        }
        this.encryptionKey = new SecretKeySpec(key, "AES");
    }

    public EncryptedValue encrypt(UUID userId, String plaintext) {
        byte[] iv = new byte[IV_LENGTH];
        secureRandom.nextBytes(iv);
        try {
            Cipher cipher = newCipher(Cipher.ENCRYPT_MODE, userId, iv);
            return new EncryptedValue(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)), iv);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法加密 API Key", exception);
        }
    }

    /**
     * A stable identifier for this deployment. Providers use it to tell installations apart, so
     * it must not change between restarts and must not be guessable from the outside. It is
     * derived from the deployment key rather than stored, so it survives a restore of the
     * database onto the same installation.
     */
    public String stableHostId() {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(encryptionKey.getEncoded(), "HmacSHA256"));
            byte[] digest = mac.doFinal("ardor-deployment-host-id".getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder("urn:uuid:");
            for (int index = 0; index < 16; index++) {
                builder.append(String.format("%02x", digest[index]));
            }
            return builder.toString();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法派生部署标识", exception);
        }
    }

    public String decrypt(UUID userId, byte[] ciphertext, byte[] iv) {
        try {
            Cipher cipher = newCipher(Cipher.DECRYPT_MODE, userId, iv);
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法解密 API Key，请检查服务端加密密钥", exception);
        }
    }

    private Cipher newCipher(int mode, UUID userId, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, encryptionKey, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
        cipher.updateAAD(userId.toString().getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    public record EncryptedValue(byte[] ciphertext, byte[] iv) {
    }
}
