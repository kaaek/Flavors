package com.flavors.notification;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The email link opens the campaign for the user's role (FR-F18.3). */
class NotificationEmailLinkTest {

    @Test
    void aBrandOpensTheBrandCampaignPage() {
        assertThat(NotificationEmailDispatcher.link("https://flavors.test/", "BRAND", 7L))
                .isEqualTo("https://flavors.test/brand/campaigns/7");
    }

    @Test
    void aCreatorOpensTheCreatorCampaignPage() {
        assertThat(NotificationEmailDispatcher.link("https://flavors.test", "CREATOR", 7L))
                .isEqualTo("https://flavors.test/creator/campaigns/7");
    }

    @Test
    void anEventWithoutACampaignHasNoLink() {
        assertThat(NotificationEmailDispatcher.link("https://flavors.test", "CREATOR", null)).isNull();
    }

    @Test
    void aLongMessageIsCutInTheSubject() {
        assertThat(NotificationEmailDispatcher.subject("x".repeat(300))).hasSize(120).endsWith("...");
    }
}