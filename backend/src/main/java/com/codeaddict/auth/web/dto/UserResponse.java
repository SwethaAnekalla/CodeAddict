package com.codeaddict.auth.web.dto;

import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;

public class UserResponse {

    private Long id;
    private String accountKey;
    private String email;
    private String displayName;
    private UserRole role;
    private UserStatus status;

    public UserResponse(Long id, String accountKey, String email, String displayName, UserRole role, UserStatus status) {
        this.id = id;
        this.accountKey = accountKey;
        this.email = email;
        this.displayName = displayName;
        this.role = role;
        this.status = status;
    }

    public static UserResponse from(User user) {
        return new UserResponse(
                user.getId(),
                user.getAccountKey(),
                user.getEmail(),
                user.getDisplayName(),
                user.getRole(),
                user.getStatus());
    }

    public Long getId() {
        return id;
    }

    public String getAccountKey() {
        return accountKey;
    }

    public String getEmail() {
        return email;
    }

    public String getDisplayName() {
        return displayName;
    }

    public UserRole getRole() {
        return role;
    }

    public UserStatus getStatus() {
        return status;
    }
}
