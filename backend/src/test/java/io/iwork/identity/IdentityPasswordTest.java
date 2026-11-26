package io.iwork.identity;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IdentityPasswordTest {
    @ParameterizedTest
    @ValueSource(strings = {"Example-password-中", "Example-password-𠀀"})
    void rejectsHanCharactersInNewPasswords(String password) {
        assertThatThrownBy(() -> IdentityService.validatePassword(password))
                .isInstanceOf(ApiFailure.class)
                .hasMessage("invalid_password");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Example-password-12", "Example-password-é"})
    void acceptsPasswordsThatMeetTheExistingLimitsWithoutHanCharacters(String password) {
        assertThatCode(() -> IdentityService.validatePassword(password)).doesNotThrowAnyException();
    }
}
