package com.codeaddict.auth.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.rate-limit")
public class RateLimitProperties {

    private int loginMaxRequests = 20;
    private Duration loginWindow = Duration.ofMinutes(1);
    private int registerMaxRequests = 5;
    private Duration registerWindow = Duration.ofHours(1);
    private List<String> trustedProxies = new ArrayList<>();

    public int getLoginMaxRequests() {
        return loginMaxRequests;
    }

    public void setLoginMaxRequests(int loginMaxRequests) {
        this.loginMaxRequests = loginMaxRequests;
    }

    public Duration getLoginWindow() {
        return loginWindow;
    }

    public void setLoginWindow(Duration loginWindow) {
        this.loginWindow = loginWindow;
    }

    public int getRegisterMaxRequests() {
        return registerMaxRequests;
    }

    public void setRegisterMaxRequests(int registerMaxRequests) {
        this.registerMaxRequests = registerMaxRequests;
    }

    public Duration getRegisterWindow() {
        return registerWindow;
    }

    public void setRegisterWindow(Duration registerWindow) {
        this.registerWindow = registerWindow;
    }

    public List<String> getTrustedProxies() {
        return trustedProxies;
    }

    public void setTrustedProxies(List<String> trustedProxies) {
        this.trustedProxies = trustedProxies != null ? new ArrayList<>(trustedProxies) : new ArrayList<>();
    }
}
