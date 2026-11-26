package io.iwork.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ModelMasterKeyStartupTest {
    private final ApplicationContextRunner application =
            new ApplicationContextRunner().withUserConfiguration(ModelCredentials.class);

    @ParameterizedTest
    @ValueSource(strings = {"", "not!base64", "c2hvcnQ="})
    void invalidProductionConfigurationPreventsStartup(String value) {
        application
                .withPropertyValues("IWORK_MODEL_MASTER_KEY=" + value)
                .run(
                        context -> {
                            assertThat(context).hasFailed();
                            assertThat(context.getStartupFailure())
                                    .hasRootCauseMessage(
                                            "IWORK_MODEL_MASTER_KEY must contain 32 Base64-encoded random bytes.");
                        });
    }

    @Test
    void developmentStartsWithAPrivateKeyAndReusesItOnRestart(@TempDir Path data) throws Exception {
        var dev =
                application
                        .withInitializer(
                                context -> context.getEnvironment().setActiveProfiles("dev"))
                        .withPropertyValues(
                                "iwork.files-directory=" + data.resolve("files"),
                                "IWORK_MODEL_MASTER_KEY=");
        dev.run(context -> assertThat(context).hasNotFailed());
        var key = data.resolve("secrets/model.key");
        assertThat(Files.getPosixFilePermissions(key))
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.getPosixFilePermissions(key.getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        var original = Files.readString(key);
        assertThat(java.util.Base64.getDecoder().decode(original)).hasSize(32);
        dev.run(context -> assertThat(context).hasNotFailed());
        assertThat(Files.readString(key)).isEqualTo(original);
    }
}
