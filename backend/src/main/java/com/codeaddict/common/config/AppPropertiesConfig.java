package com.codeaddict.common.config;

import com.codeaddict.user.service.AdminProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(AdminProperties.class)
public class AppPropertiesConfig {
}
