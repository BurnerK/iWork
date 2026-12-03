package io.iwork.model;

import io.iwork.identity.ApiFailure;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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
    private final SecretKeySpec master;

    ModelCredentials(Environment environment) throws IOException {
        var encoded = environment.getProperty("IWORK_MODEL_MASTER_KEY", "");
        if (encoded.isEmpty() && environment.matchesProfiles("dev")) {
            var files =
                    Path.of(environment.getRequiredProperty("iwork.files-directory"))
                            .toAbsolutePath();
            encoded = developmentKey(files.resolveSibling("secrets"));
        }
        this.master = decodeMaster(encoded);
    }

    private String developmentKey(Path directory) throws IOException {
        var privateDirectory = PosixFilePermissions.fromString("rwx------");
        Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(privateDirectory));
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory).equals(privateDirectory)) {
            throw new IOException(
                    "Development model key directory must be private (0700): " + directory);
        }
        var key = directory.resolve("model.key");
        var privateFile = PosixFilePermissions.fromString("rw-------");
        if (Files.notExists(key, LinkOption.NOFOLLOW_LINKS)) {
            var candidate =
                    Files.createTempFile(
                            directory,
                            ".model-",
                            ".key",
                            PosixFilePermissions.asFileAttribute(privateFile));
            try {
                var bytes = new byte[32];
                random.nextBytes(bytes);
                Files.writeString(candidate, Base64.getEncoder().encodeToString(bytes));
                try {
                    Files.createLink(key, candidate);
                } catch (FileAlreadyExistsException concurrentStart) {
                    // Read the complete key published by the other process.
                }
            } finally {
                Files.delete(candidate);
            }
        }
        if (!Files.isRegularFile(key, LinkOption.NOFOLLOW_LINKS)
                || !privateFile.containsAll(Files.getPosixFilePermissions(key))) {
            throw new IOException("Development model key must be a private regular file: " + key);
        }
        return Files.readString(key).stripTrailing();
    }

    private static SecretKeySpec decodeMaster(String encoded) {
        try {
            var bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length == 32) return new SecretKeySpec(bytes, "AES");
        } catch (IllegalArgumentException invalid) {
            // Reject malformed values without including secret material in the startup error.
        }
        throw new IllegalStateException(
                "IWORK_MODEL_MASTER_KEY must contain 32 Base64-encoded random bytes.");
    }

    private Cipher cipher(int mode, byte[] nonce, String modelId, String url)
            throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, master, new GCMParameterSpec(128, nonce));
        cipher.updateAAD((modelId + "\n" + url).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    String encrypt(String modelId, String url, String key) {
        httpsUrl(url, 400);
        return encryptBound(modelId, url, key);
    }

    String encryptBound(String modelId, String url, String key) {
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
        return decryptBound(modelId, url, encoded);
    }

    String decryptBound(String modelId, String url, String encoded) {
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
