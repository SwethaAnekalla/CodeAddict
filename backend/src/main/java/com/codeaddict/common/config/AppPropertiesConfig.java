package com.codeaddict.common.config;

import com.codeaddict.auth.config.CookieProperties;
import com.codeaddict.auth.config.CorsProperties;
import com.codeaddict.auth.config.JwtProperties;
import com.codeaddict.auth.config.LockoutProperties;
import com.codeaddict.auth.config.RateLimitProperties;
import com.codeaddict.user.service.AdminProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({AdminProperties.class, JwtProperties.class,
        CookieProperties.class, CorsProperties.class, LockoutProperties.class, RateLimitProperties.class})
public class AppPropertiesConfig {
}
