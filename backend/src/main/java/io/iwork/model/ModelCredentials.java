package io.iwork.model;

import io.iwork.identity.ApiFailure;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
class ModelCredentials {
    private static final int NONCE_BYTES = 12;
    private final SecureRandom random = new SecureRandom();
    private final Environment environment;

    ModelCredentials(Environment environment) {
        this.environment = environment;
    }

    private Cipher cipher(int mode, byte[] nonce, String modelId, String url)
            throws GeneralSecurityException {
        var encoded = environment.getProperty("IWORK_MODEL_MASTER_KEY", "");
        var master = Base64.getDecoder().decode(encoded);
        if (master.length != 32) throw new ApiFailure(503, "credential_not_configured");
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(master, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD((modelId + "\n" + url).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    String encrypt(String modelId, String url, String key) {
        httpsUrl(url, 400);
        var nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            var ciphertext =
                    cipher(Cipher.ENCRYPT_MODE, nonce, modelId, url)
                            .doFinal(key.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder()
                    .encodeToString(
                            ByteBuffer.allocate(NONCE_BYTES + ciphertext.length)
                                    .put(nonce)
                                    .put(ciphertext)
                                    .array());
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new ApiFailure(503, "credential_not_configured");
        }
    }

    String decrypt(String modelId, String url, String encoded) {
        httpsUrl(url, 503);
        try {
            var envelope = Base64.getDecoder().decode(encoded);
            if (envelope.length <= NONCE_BYTES + 16)
                throw new ApiFailure(503, "credential_not_configured");
            var nonce = java.util.Arrays.copyOf(envelope, NONCE_BYTES);
            return new String(
                    cipher(Cipher.DECRYPT_MODE, nonce, modelId, url)
                            .doFinal(envelope, NONCE_BYTES, envelope.length - NONCE_BYTES),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new ApiFailure(503, "credential_not_configured");
        }
    }

    static void requireOrigin(URI approved, String url) {
        var request = httpsUrl(url, 503);
        if (!approved.getHost().equalsIgnoreCase(request.getHost())
                || approved.getPort() != request.getPort())
            throw new ApiFailure(503, "credential_not_configured");
    }

    private static URI httpsUrl(String url, int status) {
        try {
            var uri = URI.create(url);
            if ("https".equals(uri.getScheme())
                    && uri.getHost() != null
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null) return uri;
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(status, "invalid_model_url");
        }
        throw new ApiFailure(status, "invalid_model_url");
    }
}
