package com.codeaddict.auth.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@JsonIgnoreProperties(ignoreUnknown = false)
public class RegisterRequest {

    @NotBlank(message = "Name is required")
    @Size(max = 60, message = "Name must be at most 60 characters")
    private String name;

    @NotBlank(message = "Email is required")
    @Email(message = "Email must be valid")
    @Size(max = 254, message = "Email must be at most 254 characters")
    private String email;

    @NotBlank(message = "Password is required")
    @Size(min = 8, max = 128, message = "Password must be 8-128 characters")
    @Pattern(regexp = "(?s).*\\d.*", message = "Password must contain a digit")
    private String password;

    @NotNull(message = "Privacy notice must be acknowledged")
    @AssertTrue(message = "Privacy notice must be acknowledged")
    private Boolean privacyNoticeAccepted;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public Boolean getPrivacyNoticeAccepted() {
        return privacyNoticeAccepted;
    }

    public void setPrivacyNoticeAccepted(Boolean privacyNoticeAccepted) {
        this.privacyNoticeAccepted = privacyNoticeAccepted;
    }
}
