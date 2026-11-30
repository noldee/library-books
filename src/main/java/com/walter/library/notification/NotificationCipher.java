package com.walter.library.notification;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class NotificationCipher {
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    NotificationCipher(@Value("${library.jwt-secret}") String secret) throws GeneralSecurityException {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getDecoder().decode(secret), "HmacSHA256"));
        key = new SecretKeySpec(mac.doFinal("superlibrary/outbox/v1".getBytes(StandardCharsets.UTF_8)), "AES");
    }

    String seal(String content) {
        byte[] iv = new byte[12];
        random.nextBytes(iv);
        return Base64.getEncoder().encodeToString(iv) + "." +
            Base64.getEncoder().encodeToString(crypt(Cipher.ENCRYPT_MODE, iv, content.getBytes(StandardCharsets.UTF_8)));
    }

    String open(String content) {
        String[] parts = content.split("\\.", 2);
        var decoder = Base64.getDecoder();
        return new String(crypt(Cipher.DECRYPT_MODE, decoder.decode(parts[0]), decoder.decode(parts[1])),
            StandardCharsets.UTF_8);
    }

    private byte[] crypt(int mode, byte[] iv, byte[] content) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, iv));
            return cipher.doFinal(content);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("No se pudo procesar el contenido de la notificación", error);
        }
    }
}
