package com.codeaddict.user.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Admin seed inputs. Bound from ADMIN_EMAIL / ADMIN_PASSWORD / ADMIN_NAME
 * environment variables via application.yml; blank means "not provided".
 */
@ConfigurationProperties(prefix = "admin")
public class AdminProperties {

    private String email = "";
    private String password = "";
    private String name = "";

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

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }
}
