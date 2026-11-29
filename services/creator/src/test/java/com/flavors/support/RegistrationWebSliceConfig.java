package com.flavors.support;

import com.flavors.exception.CreatorExceptionHandler;
import com.flavors.platform.security.PlatformSecurityConfiguration;
import com.flavors.platform.web.PlatformExceptionHandler;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;

@TestConfiguration(proxyBeanMethods = false)
@Import({PlatformSecurityConfiguration.class, PlatformExceptionHandler.class, CreatorExceptionHandler.class})
public class RegistrationWebSliceConfig {
}
