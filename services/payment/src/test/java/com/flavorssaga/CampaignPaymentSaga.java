package com.flavorssaga;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Tag;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.annotation.AliasFor;
import org.springframework.test.context.TestPropertySource;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Tag("campaign-payment")
@TestPropertySource(properties = {
        "spring.config.location=classpath:/campaign-saga/",
        "spring.flyway.locations=filesystem:../../backend/src/main/resources/db/migration"
})
@SpringBootTest(classes = CampaignPaymentTestApplication.class)
public @interface CampaignPaymentSaga {

    @AliasFor(annotation = SpringBootTest.class, attribute = "properties")
    String[] properties() default {};
}
