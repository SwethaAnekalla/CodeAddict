package com.codeaddict.auth.web.dto;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Size;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AuthRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    private static LoginRequest login(String email, String password) {
        LoginRequest request = new LoginRequest();
        request.setEmail(email);
        request.setPassword(password);
        return request;
    }

    private static boolean hasSizeViolation(Set<ConstraintViolation<LoginRequest>> violations,
                                            String field) {
        return violations.stream().anyMatch(v -> v.getPropertyPath().toString().equals(field)
                && v.getConstraintDescriptor().getAnnotation().annotationType() == Size.class);
    }

    @Test
    void loginEmailAllows254CharactersAndRejects255() {
        String email254 = "a".repeat(242) + "@example.com";
        String email255 = "a".repeat(243) + "@example.com";
        assertThat(email254).hasSize(254);
        assertThat(email255).hasSize(255);

        assertThat(hasSizeViolation(validator.validate(login(email254, "Passw0rd")), "email")).isFalse();
        assertThat(hasSizeViolation(validator.validate(login(email255, "Passw0rd")), "email")).isTrue();
    }

    @Test
    void loginPasswordAllows128CharactersAndRejects129() {
        String pass128 = "p".repeat(127) + "1";
        String pass129 = "p".repeat(128) + "1";
        assertThat(pass128).hasSize(128);
        assertThat(pass129).hasSize(129);

        assertThat(hasSizeViolation(validator.validate(login("user@example.com", pass128)), "password")).isFalse();
        assertThat(hasSizeViolation(validator.validate(login("user@example.com", pass129)), "password")).isTrue();
    }

    @Test
    void loginPasswordDoesNotRejectShortExistingPasswordsAtBeanValidationLayer() {
        assertThat(hasSizeViolation(validator.validate(login("user@example.com", "abc123")), "password")).isFalse();
    }

    @Test
    void registerPasswordDigitCheckMatchesAcrossNewlinesAndStillRejectsDigitlessPasswords() {
        RegisterRequest withDigitAfterNewline = new RegisterRequest();
        withDigitAfterNewline.setName("Test User");
        withDigitAfterNewline.setEmail("user@example.com");
        withDigitAfterNewline.setPassword("Password\n123");
        withDigitAfterNewline.setPrivacyNoticeAccepted(true);

        assertThat(validator.validate(withDigitAfterNewline)).isEmpty();

        withDigitAfterNewline.setPassword("Password\nWithoutDigits");
        assertThat(validator.validate(withDigitAfterNewline)).anyMatch(
                v -> v.getPropertyPath().toString().equals("password"));
    }
}
