package com.flavors.service.impl;

import static com.flavors.platform.messaging.MessagingTopology.OFFER_EVENTS_QUEUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.flavors.TestcontainersConfiguration;
import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.contracts.events.v1.CampaignStatusChangedV1;
import com.flavors.contracts.internal.v1.InternalOffersV1;
import com.flavors.dto.OfferRequest;
import com.flavors.dto.OfferResponse;
import com.flavors.enums.OfferState;
import com.flavors.exception.CampaignNotFoundException;
import com.flavors.exception.OfferCreatorRequiredException;
import com.flavors.exception.OfferLockedException;
import com.flavors.exception.OfferValidationException;
import com.flavors.platform.outbox.EventCodec;
import com.flavors.platform.web.ProblemException;
import com.flavors.service.OfferService;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * UC-F10.1 against real Postgres: TC-F10.1.1 to TC-F10.1.4, EX-F10.1.1 to EX-F10.1.3, every field rule, who may change
 * the offer and when, and whether it is live (FR-F10.4). Each test makes its own brand, creator and campaign.
 */
@Import({TestcontainersConfiguration.class, OfferServiceImplIT.RabbitInfrastructure.class})
@SpringBootTest(properties = {
        "flavors.platform.messaging.consumers-enabled=true",
        "flavors.platform.messaging.retry-delays=100ms",
        "flavors.platform.messaging.max-attempts=2"})
@AutoConfigureMockMvc
class OfferServiceImplIT {

    @TestConfiguration(proxyBeanMethods = false)
    static class RabbitInfrastructure {

        @Bean
        @ServiceConnection
        RabbitMQContainer rabbit() {
            return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-alpine"));
        }

        @Bean
        Clock offerTestClock() {
            return TEST_CLOCK;
        }
    }

    /** The service reads "today" and the expiry midnight in this zone, so the tests do too. */
    private static final ZoneId BEIRUT = ZoneId.of("Asia/Beirut");
    private static final Clock TEST_CLOCK = Clock.fixed(Instant.parse("2026-11-28T13:00:00Z"), BEIRUT);
    private static final LocalDate TODAY = LocalDate.now(TEST_CLOCK);

    private static final List<DayOfWeek> WEEKDAYS = List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);

    @Autowired
    OfferService service;

    @Autowired
    OfferSuggestionService suggestions;

    @MockitoBean
    JwtDecoder jwtDecoder;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    MockMvc mvc;

    @Autowired
    RabbitTemplate rabbit;

    @Autowired
    EventCodec codec;

    @DynamicPropertySource
    static void claimKeys(DynamicPropertyRegistry registry) {
        OfferClaimServiceIT.claimKeys(registry);
    }

    @Test
    void suggestionIsAdvisoryAndBothParticipantsCanReadItsLatestText() throws Exception {
        Brand brand = brand();
        long creator = creator();
        long campaign = draft(brand, creator);
        setStatus(campaign, "AWAITING_CREATOR_RESPONSE");
        String creatorPath = suggestionPath("creator", campaign);
        String brandPath = suggestionPath("brand", campaign);
        String creatorToken = bearer(creator, "CREATOR");
        String brandToken = bearer(brand.id, "BRAND");

        mvc.perform(get(creatorPath).header("Authorization", creatorToken)).andExpect(status().isNoContent());
        mvc.perform(get(brandPath).header("Authorization", brandToken)).andExpect(status().isNoContent());
        mvc.perform(suggestionPut(creatorPath, creatorToken, """
                {"text":"  Try a weekend special.  "}
                """)).andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("Try a weekend special."))
                .andExpect(jsonPath("$.creatorId").value(creator))
                .andExpect(jsonPath("$.campaignId").value(campaign))
                .andExpect(jsonPath("$.createdAt").exists())
                .andExpect(jsonPath("$.updatedAt").exists());
        assertThat(offerCount(campaign)).isZero();

        var actualOffer = service.save(brand.id, campaign, minimal(20));
        setStatus(campaign, "AWAITING_PAYMENT");
        jdbc.update("""
                INSERT INTO escrow_payment (campaign_id, creator_id, amount_cents, provider)
                VALUES (?, ?, 25000, 'demo')
                """, campaign, creator);
        var campaignBefore = jdbc.queryForMap("SELECT * FROM campaign WHERE id = ?", campaign);
        var escrowBefore = jdbc.queryForList("SELECT * FROM escrow_payment WHERE campaign_id = ?", campaign);
        mvc.perform(suggestionPut(creatorPath, creatorToken, """
                {"text":"Try a lunch special instead."}
                """)).andExpect(status().isOk());
        assertThat(suggestionCount(campaign)).isEqualTo(1);
        assertThat(service.get(brand.id, campaign)).contains(actualOffer);
        assertThat(jdbc.queryForMap("SELECT * FROM campaign WHERE id = ?", campaign)).isEqualTo(campaignBefore);
        assertThat(jdbc.queryForList("SELECT * FROM escrow_payment WHERE campaign_id = ?", campaign))
                .isEqualTo(escrowBefore);

        setStatus(campaign, "ACTIVE");
        mvc.perform(get(creatorPath).header("Authorization", creatorToken)).andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("Try a lunch special instead."));
        mvc.perform(get(brandPath).header("Authorization", brandToken)).andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("Try a lunch special instead."));
    }

    @Test
    void suggestionRoutesEnforceAuthenticationRolesAndOwnership() throws Exception {
        Brand brand = brand();
        long creator = creator();
        long campaign = draft(brand, creator);
        setStatus(campaign, "COUNTERED");
        String creatorPath = suggestionPath("creator", campaign);
        String brandPath = suggestionPath("brand", campaign);
        String creatorToken = bearer(creator, "CREATOR");
        String brandToken = bearer(brand.id, "BRAND");
        String otherCreator = bearer(creator(), "CREATOR");
        String otherBrand = bearer(brand().id, "BRAND");
        String body = """
                {"text":"Lunch special"}
                """;

        mvc.perform(get(creatorPath)).andExpect(status().isUnauthorized());
        mvc.perform(get(brandPath)).andExpect(status().isUnauthorized());
        // Use the real SPA cookie flow. MockMvc's csrf() replaces the shared filter's token repository.
        var csrf = mvc.perform(put(creatorPath).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden()).andReturn().getResponse().getCookie("XSRF-TOKEN");
        assertThat(csrf).isNotNull();
        mvc.perform(put(creatorPath).cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(creatorPath).header("Authorization", brandToken)).andExpect(status().isForbidden());
        mvc.perform(suggestionPut(creatorPath, brandToken, body)).andExpect(status().isForbidden());
        mvc.perform(get(brandPath).header("Authorization", creatorToken)).andExpect(status().isForbidden());
        mvc.perform(suggestionPut(brandPath, brandToken, body)).andExpect(status().isMethodNotAllowed());
        mvc.perform(suggestionPut(brandPath.replace("/suggestion", ""), creatorToken, body))
                .andExpect(status().isForbidden());
        mvc.perform(suggestionPut(creatorPath, otherCreator, body)).andExpect(status().isNotFound());
        mvc.perform(suggestionPut(creatorPath, creatorToken, body)).andExpect(status().isOk());
        mvc.perform(suggestionPut(creatorPath, otherCreator, body)).andExpect(status().isNotFound());
        mvc.perform(get(creatorPath).header("Authorization", otherCreator)).andExpect(status().isNotFound());
        mvc.perform(get(brandPath).header("Authorization", otherBrand)).andExpect(status().isNotFound());
        mvc.perform(get(suggestionPath("creator", Long.MAX_VALUE)).header("Authorization", creatorToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void invalidSuggestionTextIsRejected() throws Exception {
        long creator = creator();
        long campaign = draft(brand(), creator);
        setStatus(campaign, "AWAITING_PAYMENT");
        String token = bearer(creator, "CREATOR");
        for (String body : List.of("null", "{", "{}", "{\"text\":null}", "{\"text\":42}",
                "{\"text\":\"\"}", "{\"text\":\"   \"}", "{\"text\":\"\\u00a0\\t\"}",
                "{\"text\":\"x\\u0000\"}",
                "{\"text\":\"" + "x".repeat(1001) + "\"}")) {
            mvc.perform(suggestionPut(suggestionPath("creator", campaign), token, body))
                    .andExpect(status().isBadRequest());
        }
        assertThat(suggestionCount(campaign)).isZero();
        String boundary = "🍔".repeat(1000);
        mvc.perform(suggestionPut(suggestionPath("creator", campaign), token,
                "{\"text\":\" " + boundary + " \"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value(boundary));
    }

    @Test
    void assignedCreatorCannotDiscoverDraftThroughSuggestionEndpoints() throws Exception {
        long creator = creator();
        long campaign = draft(brand(), creator);
        String path = suggestionPath("creator", campaign);
        String token = bearer(creator, "CREATOR");
        mvc.perform(get(path).header("Authorization", token)).andExpect(status().isNotFound());
        mvc.perform(suggestionPut(path, token, "{\"text\":\"Weekend special\"}"))
                .andExpect(status().isNotFound());
        assertThat(suggestionCount(campaign)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "COMPLETED", "CANCELLED", "REJECTED", "DISPUTED", "EXPIRED", "DECLINED",
            "AWAITING_CREATOR_RECONFIRMATION"})
    void ineligibleCampaignsRejectNewAndUpdatedSuggestions(String campaignStatus) throws Exception {
        long creator = creator();
        Brand brand = brand();
        long campaign = draft(brand, creator);
        String path = suggestionPath("creator", campaign);
        String token = bearer(creator, "CREATOR");
        String body = """
                {"text":"Weekend special"}
                """;
        setStatus(campaign, campaignStatus);
        mvc.perform(suggestionPut(path, token, body)).andExpect(status().isConflict());
        assertThat(suggestionCount(campaign)).isZero();

        setStatus(campaign, "AWAITING_PAYMENT");
        suggestions.save(creator, campaign, "Original text");
        setStatus(campaign, campaignStatus);
        mvc.perform(suggestionPut(path, token, body)).andExpect(status().isConflict());
        assertThat(suggestionCount(campaign)).isEqualTo(1);
        mvc.perform(get(path).header("Authorization", token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("Original text"));
        mvc.perform(get(suggestionPath("brand", campaign)).header("Authorization", bearer(brand.id(), "BRAND")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("Original text"));
    }

    @Test
    void concurrentSuggestionSavesKeepOneRow() throws Exception {
        long creator = creator();
        long campaign = draft(brand(), creator);
        setStatus(campaign, "AWAITING_PAYMENT");
        try (var workers = Executors.newFixedThreadPool(2);
             var lock = dataSource.getConnection()) {
            lock.setAutoCommit(false);
            execute(lock, "SELECT id FROM campaign WHERE id = ? FOR UPDATE", campaign);
            var first = workers.submit(() -> suggestions.save(creator, campaign, "Weekend special"));
            var second = workers.submit(() -> suggestions.save(creator, campaign, "Lunch special"));
            awaitWaitingForCampaignLock(2);
            lock.commit();
            assertThat(first.get(10, TimeUnit.SECONDS).createdAt())
                    .isEqualTo(second.get(10, TimeUnit.SECONDS).createdAt());
        }
        assertThat(suggestionCount(campaign)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "CANCELLED", "REMOVED"})
    void aWaitingSuggestionWriterSeesTheCommittedCampaignStatus(String newStatus) throws Exception {
        long creator = creator();
        long campaign = draft(brand(), creator);
        setStatus(campaign, "AWAITING_PAYMENT");
        try (var workers = Executors.newSingleThreadExecutor();
             var transition = dataSource.getConnection()) {
            transition.setAutoCommit(false);
            try (var statement = transition.prepareStatement(
                    "UPDATE campaign SET status = ?, removed_reason = ? WHERE id = ?")) {
                statement.setString(1, newStatus);
                statement.setString(2, newStatus.equals("REMOVED") ? "Admin removed this campaign" : null);
                statement.setLong(3, campaign);
                statement.executeUpdate();
            }
            var save = workers.submit(() -> suggestions.save(creator, campaign, "Weekend special"));
            awaitWaitingForCampaignLock(1);
            transition.commit();
            assertThatThrownBy(() -> save.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ProblemException.class)
                    .hasMessageContaining("Offer suggestions cannot be edited");
        }
        assertThat(suggestionCount(campaign)).isZero();
    }

    private static String suggestionPath(String role, long campaign) {
        return "/api/" + role + "/campaigns/" + campaign + "/offer/suggestion";
    }

    private static MockHttpServletRequestBuilder suggestionPut(String path, String token, String body) {
        return put(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private String bearer(long id, String role) {
        String token = "token-" + id;
        when(jwtDecoder.decode(token)).thenReturn(Jwt.withTokenValue(token).header("alg", "RS256")
                .subject(Long.toString(id)).claim("role", role).build());
        return "Bearer " + token;
    }

    private int suggestionCount(long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM offer_suggestion WHERE campaign_id = ?", Integer.class, campaign);
    }

    // TC-F10.1.1
    @Test
    void a20PercentOfferWithConditionsIsSavedAndLinkedToTheCampaignAndCreator() {
        Brand brand = brand("Hamra", "Achrafieh");
        long creator = creator();
        long campaign = draft(brand, creator);

        OfferResponse saved = service.save(brand.id, campaign, new OfferRequest(20, TODAY.plusDays(30), WEEKDAYS,
                "12:00", "15:30", true, null, 2_000L, 100, 2));

        assertThat(saved.campaignId()).isEqualTo(campaign);
        assertThat(saved.creatorId()).isEqualTo(creator);
        assertThat(saved.discountPercent()).isEqualTo(20);
        assertThat(saved.expiresOn()).isEqualTo(TODAY.plusDays(30));
        // It works through the whole expiry day: it stops at the next midnight in Beirut.
        assertThat(saved.expiresAt()).isEqualTo(TODAY.plusDays(31).atStartOfDay(BEIRUT).toInstant());
        assertThat(saved.validDays()).containsExactlyElementsOf(WEEKDAYS);
        assertThat(saved.validFrom()).isEqualTo("12:00");
        assertThat(saved.validTo()).isEqualTo("15:30");
        assertThat(saved.allBranches()).isTrue();
        assertThat(saved.branchIds()).isEmpty();
        assertThat(saved.minPurchaseCents()).isEqualTo(2_000);
        assertThat(saved.maxRedemptions()).isEqualTo(100);
        assertThat(saved.perPersonLimit()).isEqualTo(2);
        assertThat(saved.redemptions()).isZero();
        assertThat(saved.state()).isEqualTo(OfferState.NOT_LIVE_YET);
        assertThat(saved.editable()).isTrue();

        // The row agrees, including the day bits (Monday to Friday = 1 + 2 + 4 + 8 + 16). JDBC reads smallint as Integer.
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM offer WHERE campaign_id = ?", campaign);
        assertThat(row).containsEntry("id", saved.id()).containsEntry("discount_percent", 20)
                .containsEntry("valid_days", 31).containsEntry("all_branches", true)
                .containsEntry("min_purchase_cents", 2_000L).containsEntry("max_redemptions", 100)
                .containsEntry("per_person_limit", 2);
        // And it reads back the same (the database keeps microseconds, so the save time may differ in the last digits).
        assertThat(service.get(brand.id, campaign)).hasValueSatisfying(read -> assertThat(read)
                .usingRecursiveComparison().ignoringFields("updatedAt").isEqualTo(saved));
        assertThat(audit("OFFER_CREATED", campaign)).isEqualTo(1);
    }

    // TC-F10.1.2, EX-F10.1.1
    @Test
    void withoutAPerPersonLimitEachPersonCanUseItOnce() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        OfferResponse saved = service.save(brand.id, campaign, minimal(15));

        assertThat(saved.perPersonLimit()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT per_person_limit FROM offer WHERE campaign_id = ?", Short.class, campaign))
                .isEqualTo((short) 1);
        // The other conditions left out get their defaults too: every day, all day, all branches, no minimum, no maximum.
        assertThat(saved.validDays()).containsExactly(DayOfWeek.values());
        assertThat(saved.validFrom()).isNull();
        assertThat(saved.validTo()).isNull();
        assertThat(saved.allBranches()).isTrue();
        assertThat(saved.minPurchaseCents()).isZero();
        assertThat(saved.maxRedemptions()).isNull();
    }

    // TC-F10.1.3, EX-F10.1.2
    @Test
    void selectedBranchesAreSavedAndTheOfferIsLimitedToThem() {
        Brand brand = brand("Hamra", "Achrafieh", "Jounieh");
        long campaign = draft(brand, creator());
        List<Long> chosen = List.of(brand.branchIds.get(0), brand.branchIds.get(2));

        OfferResponse saved = service.save(brand.id, campaign, new OfferRequest(10, TODAY.plusDays(7), null,
                null, null, false, chosen, null, null, null));

        assertThat(saved.allBranches()).isFalse();
        assertThat(saved.branchIds()).containsExactlyInAnyOrderElementsOf(chosen);
        assertThat(jdbc.queryForList("SELECT branch_id FROM offer_branch WHERE offer_id = ?", Long.class, saved.id()))
                .containsExactlyInAnyOrderElementsOf(chosen);
        assertThat(jdbc.queryForObject("SELECT all_branches FROM offer WHERE id = ?", Boolean.class, saved.id())).isFalse();
    }

    // TC-F10.1.4, EX-F10.1.3
    @Test
    void aDiscountOf150PercentIsRefusedAndNothingIsSaved() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        assertRefused(brand, campaign, minimal(150), "discountPercent");
        assertRefused(brand, campaign, minimal(0), "discountPercent");
        assertRefused(brand, campaign, minimal(null), "discountPercent");
        assertThat(offerCount(campaign)).isZero();

        // The edges are allowed.
        assertThat(service.save(brand.id, campaign, minimal(1)).discountPercent()).isEqualTo(1);
        assertThat(service.save(brand.id, campaign, minimal(100)).discountPercent()).isEqualTo(100);
    }

    // EX-F10.1.3. Bound to Integer, Jackson would have cut 100.9 down to 100 before the range check.
    @Test
    void fractionalNumbersAreRefusedNotCutDown() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        OfferRequest fractions = new OfferRequest(new BigDecimal("100.9"), TODAY.plusDays(7), null, null, null, null,
                null, new BigDecimal("1999.5"), new BigDecimal("10.5"), new BigDecimal("1.5"));
        assertThatThrownBy(() -> service.save(brand.id, campaign, fractions))
                .isInstanceOfSatisfying(OfferValidationException.class, e -> assertThat(e.getErrors())
                        .containsEntry("discountPercent", "Enter a whole number, like 20.")
                        .containsKeys("minPurchaseCents", "maxRedemptions", "perPersonLimit"));
        assertRefused(brand, campaign, new OfferRequest(new BigDecimal("0.5"), TODAY.plusDays(7), null, null, null,
                null, null, null, null, null), "discountPercent");
        assertRefused(brand, campaign, new OfferRequest(BigDecimal.valueOf(20), TODAY.plusDays(7), null, null, null,
                null, null, null, new BigDecimal("1E12"), null), "maxRedemptions");
        assertThat(offerCount(campaign)).isZero();

        // A whole number written with decimals is the same number.
        OfferResponse saved = service.save(brand.id, campaign, new OfferRequest(new BigDecimal("20.0"),
                TODAY.plusDays(7), null, null, null, null, null, new BigDecimal("2000.00"), new BigDecimal("100.0"),
                new BigDecimal("2.0")));
        assertThat(saved.discountPercent()).isEqualTo(20);
        assertThat(saved.minPurchaseCents()).isEqualTo(2000);
        assertThat(saved.maxRedemptions()).isEqualTo(100);
        assertThat(saved.perPersonLimit()).isEqualTo(2);
    }

    // FR-F10.1: the offer is linked to the campaign and its creator, and a draft can be saved with a name only.
    @Test
    void aDraftWithoutACreatorGetsNoOfferUntilOneIsChosen() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, null);

        assertThatThrownBy(() -> service.save(brand.id, campaign, minimal(20)))
                .isInstanceOf(OfferCreatorRequiredException.class);
        assertThat(offerCount(campaign)).isZero();
        assertThat(audit("OFFER_CREATED", campaign)).isZero();
        assertThat(service.get(brand.id, campaign)).isEmpty();

        // Once the brand chooses the creator on the draft, the offer saves and is linked to her.
        long creator = creator();
        jdbc.update("UPDATE campaign SET creator_id = ? WHERE id = ?", creator, campaign);
        assertThat(service.save(brand.id, campaign, minimal(20)).creatorId()).isEqualTo(creator);
    }

    // EX-F10.1.3
    @Test
    void anExpiryInThePastIsRefusedButTodayIsAllowed() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        assertRefused(brand, campaign, expiring(TODAY.minusDays(1)), "expiresOn");
        assertRefused(brand, campaign, expiring(null), "expiresOn");
        assertThat(offerCount(campaign)).isZero();

        assertThat(service.save(brand.id, campaign, expiring(TODAY)).expiresOn()).isEqualTo(TODAY);
    }

    @Test
    void everyFieldRuleIsCheckedAndAllWrongFieldsComeBackTogether() {
        Brand brand = brand("Hamra");
        Brand other = brand("Elsewhere");
        long campaign = draft(brand, creator());

        assertRefused(brand, campaign, new OfferRequest(20, TODAY.plusDays(7), List.of(), null, null, null, null, null,
                null, null), "validDays");
        assertRefused(brand, campaign, hours("12:00", null), "validTo");
        assertRefused(brand, campaign, hours(null, "15:00"), "validFrom");
        assertRefused(brand, campaign, hours("15:00", "12:00"), "validTo");
        assertRefused(brand, campaign, hours("12:00", "12:00"), "validTo");
        assertRefused(brand, campaign, hours("noon", "15:00"), "validFrom");
        // The page works in hours and minutes, so seconds would be lost on the next save.
        assertRefused(brand, campaign, hours("12:00:30", "15:00"), "validFrom");
        assertRefused(brand, campaign, hours("12:00", "15:00:00.5"), "validTo");
        assertRefused(brand, campaign, branches(List.of()), "branchIds");
        assertRefused(brand, campaign, branches(other.branchIds), "branchIds");
        assertRefused(brand, campaign, new OfferRequest(20, TODAY.plusDays(7), null, null, null, null, null, -1L, null,
                null), "minPurchaseCents");
        assertRefused(brand, campaign, new OfferRequest(20, TODAY.plusDays(7), null, null, null, null, null, null, 0,
                null), "maxRedemptions");
        assertRefused(brand, campaign, new OfferRequest(20, TODAY.plusDays(7), null, null, null, null, null, null, null,
                0), "perPersonLimit");
        assertRefused(brand, campaign, new OfferRequest(20, TODAY.plusDays(7), null, null, null, null, null, null, null,
                101), "perPersonLimit");

        OfferRequest manyWrong = new OfferRequest(150, TODAY.minusDays(1), List.of(), "12:00", null, false, List.of(),
                -1L, 0, 0);
        assertThatThrownBy(() -> service.save(brand.id, campaign, manyWrong))
                .isInstanceOfSatisfying(OfferValidationException.class, e -> assertThat(e.getErrors()).containsOnlyKeys(
                        "discountPercent", "expiresOn", "validDays", "validTo", "branchIds", "minPurchaseCents",
                        "maxRedemptions", "perPersonLimit"));
        assertThat(offerCount(campaign)).isZero();
    }

    @Test
    void hoursWithZeroSecondsAreTheSameWholeMinutes() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        OfferResponse saved = service.save(brand.id, campaign, hours("12:00:00", "15:30:00"));

        assertThat(saved.validFrom()).isEqualTo("12:00");
        assertThat(saved.validTo()).isEqualTo("15:30");
        assertThat(jdbc.queryForObject("SELECT valid_to::text FROM offer WHERE campaign_id = ?", String.class, campaign))
                .isEqualTo("15:30:00");
    }

    @Test
    void savingAgainReplacesEveryConditionOfTheSameOffer() {
        Brand brand = brand("Hamra", "Achrafieh");
        long campaign = draft(brand, creator());
        OfferResponse first = service.save(brand.id, campaign, new OfferRequest(20, TODAY.plusDays(7), WEEKDAYS,
                "12:00", "15:00", false, List.of(brand.branchIds.get(0)), 1_000L, 50, 3));

        OfferResponse second = service.save(brand.id, campaign, minimal(25));

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.discountPercent()).isEqualTo(25);
        assertThat(second.validDays()).containsExactly(DayOfWeek.values());
        assertThat(second.validFrom()).isNull();
        assertThat(second.allBranches()).isTrue();
        assertThat(second.perPersonLimit()).isEqualTo(1);
        assertThat(offerCount(campaign)).isEqualTo(1);
        // Back to all branches: the old selection is gone.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_branch WHERE offer_id = ?", Integer.class, first.id()))
                .isZero();
        assertThat(audit("OFFER_CREATED", campaign)).isEqualTo(1);
        assertThat(audit("OFFER_UPDATED", campaign)).isEqualTo(1);
    }

    @Test
    void theOfferCanBeChangedUntilTheCampaignIsActiveAndIsLockedAfter() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());
        service.save(brand.id, campaign, minimal(20));

        // Sent, then waiting for payment: still the brand's to change.
        setStatus(campaign, "AWAITING_CREATOR_RESPONSE");
        assertThat(service.save(brand.id, campaign, minimal(21)).editable()).isTrue();
        setStatus(campaign, "AWAITING_PAYMENT");
        assertThat(service.save(brand.id, campaign, minimal(22)).discountPercent()).isEqualTo(22);

        // Paid and active: diners may hold QR codes, so it is locked.
        setStatus(campaign, "ACTIVE");
        assertThatThrownBy(() -> service.save(brand.id, campaign, minimal(50))).isInstanceOf(OfferLockedException.class);
        assertThat(service.get(brand.id, campaign)).hasValueSatisfying(offer -> {
            assertThat(offer.discountPercent()).isEqualTo(22);
            assertThat(offer.editable()).isFalse();
        });
    }

    @Test
    void creatorReconfirmationBlocksCreationAndKeepsExistingOffersReadOnly() {
        Brand brand = brand("Hamra");
        long creator = creator();
        long existing = draft(brand, creator);
        long missing = draft(brand, creator);
        service.save(brand.id, existing, minimal(20));
        setStatus(existing, "AWAITING_CREATOR_RECONFIRMATION");
        setStatus(missing, "AWAITING_CREATOR_RECONFIRMATION");

        assertThatThrownBy(() -> service.save(brand.id, existing, minimal(50))).isInstanceOf(OfferLockedException.class);
        assertThatThrownBy(() -> service.save(brand.id, missing, minimal(50))).isInstanceOf(OfferLockedException.class);
        assertThat(service.get(brand.id, missing)).isEmpty();
        assertThat(service.get(brand.id, existing)).hasValueSatisfying(offer -> {
            assertThat(offer.discountPercent()).isEqualTo(20);
            assertThat(offer.editable()).isFalse();
            assertThat(offer.state()).isEqualTo(OfferState.NOT_LIVE_YET);
        });
        assertThat(service.listLiveForCreator(creator)).isEmpty();
    }

    @Test
    void twoFirstSavesAtTheSameMomentMakeOneOffer() throws Exception {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        // Another request holds the campaign row, so both saves start and queue up behind it at the same time.
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            execute(other, "SELECT id FROM campaign WHERE id = ? FOR UPDATE", campaign);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<OfferResponse> a = pool.submit(() -> service.save(brand.id, campaign, minimal(20)));
                Future<OfferResponse> b = pool.submit(() -> service.save(brand.id, campaign, minimal(30)));
                awaitWaitingForCampaignLock(2);
                other.commit();

                // The lock lets them through one at a time: the first creates the offer, the second updates it.
                assertThat(a.get(30, TimeUnit.SECONDS).id()).isEqualTo(b.get(30, TimeUnit.SECONDS).id());
            } finally {
                pool.shutdownNow();
            }
        }

        assertThat(offerCount(campaign)).isEqualTo(1);
        assertThat(audit("OFFER_CREATED", campaign)).isEqualTo(1);
        assertThat(audit("OFFER_UPDATED", campaign)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT discount_percent FROM offer WHERE campaign_id = ?", Integer.class,
                campaign)).isIn(20, 30);
    }

    @Test
    void aChangeSavedWhileThePaymentActivatesTheCampaignIsRefused() throws Exception {
        Brand brand = brand("Hamra");
        long creator = creator();
        long campaign = draft(brand, creator);
        service.save(brand.id, campaign, minimal(20));
        setStatus(campaign, "AWAITING_PAYMENT");

        // The payment holds the campaign row while it activates the campaign (EEC-44 locks the same row).
        try (Connection payment = dataSource.getConnection()) {
            payment.setAutoCommit(false);
            execute(payment, "SELECT id FROM campaign WHERE id = ? FOR UPDATE", campaign);

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<OfferResponse> change = pool.submit(() -> service.save(brand.id, campaign, minimal(90)));
                awaitWaitingForCampaignLock(1);
                execute(payment, "UPDATE campaign SET status = 'ACTIVE' WHERE id = ?", campaign);
                payment.commit();

                // The change waited for the payment, then saw the campaign active and was refused.
                assertThatThrownBy(() -> change.get(30, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(OfferLockedException.class);
            } finally {
                pool.shutdownNow();
            }
        }

        assertThat(service.get(brand.id, campaign)).hasValueSatisfying(offer -> {
            assertThat(offer.discountPercent()).isEqualTo(20);
            assertThat(offer.state()).isEqualTo(OfferState.LIVE);
            assertThat(offer.editable()).isFalse();
        });
        assertThat(audit("OFFER_UPDATED", campaign)).isZero();
    }

    @Test
    void aCampaignThatEndedWithoutGoingActiveCantGetAnOffer() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());
        setStatus(campaign, "REJECTED");

        assertThatThrownBy(() -> service.save(brand.id, campaign, minimal(20))).isInstanceOf(OfferLockedException.class);
        assertThat(offerCount(campaign)).isZero();
    }

    @Test
    void anotherBrandsCampaignIsNotFound() {
        Brand brand = brand("Hamra");
        Brand other = brand("Elsewhere");
        long campaign = draft(brand, creator());
        service.save(brand.id, campaign, minimal(20));

        assertThatThrownBy(() -> service.get(other.id, campaign)).isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> service.save(other.id, campaign, minimal(90)))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThat(service.get(brand.id, campaign)).hasValueSatisfying(o -> assertThat(o.discountPercent()).isEqualTo(20));
    }

    @Test
    void aCampaignWithoutAnOfferHasNone() {
        Brand brand = brand("Hamra");
        long campaign = draft(brand, creator());

        assertThat(service.get(brand.id, campaign)).isEmpty();
    }

    // FR-F10.4
    @Test
    void theOfferIsLiveOnlyWhileTheCampaignIsActiveBeforeTheExpiryAndBelowTheMaximum() {
        Brand brand = brand("Hamra");
        long creator = creator();
        long campaign = draft(brand, creator);
        service.save(brand.id, campaign, new OfferRequest(20, TODAY.plusDays(7), null, null, null, null, null, null, 2,
                null));
        setStatus(campaign, "AWAITING_CREATOR_RESPONSE");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.NOT_LIVE_YET);
        assertThat(service.listLiveForCreator(creator)).isEmpty();

        setStatus(campaign, "ACTIVE");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.LIVE);
        assertThat(service.listLiveForCreator(creator)).singleElement().satisfies(offer -> {
            assertThat(offer.restaurant()).isEqualTo("Karim Burgers");
            assertThat(offer.discountPercent()).isEqualTo(20);
            assertThat(offer.branches()).singleElement().satisfies(branch -> {
                assertThat(branch.name()).isEqualTo("Hamra");
                assertThat(branch.location()).isEqualTo("Beirut");
            });
        });
        assertThat(service.listLiveForCreator(creator())).isEmpty();

        // Its maximum of 2 redemptions is reached.
        redeem(brand, creator, campaign);
        assertThat(service.get(brand.id, campaign)).hasValueSatisfying(o -> {
            assertThat(o.redemptions()).isEqualTo(1);
            assertThat(o.state()).isEqualTo(OfferState.LIVE);
        });
        redeem(brand, creator, campaign);
        assertThat(state(brand, campaign)).isEqualTo(OfferState.FULL);
        assertThat(service.listLiveForCreator(creator)).isEmpty();

        setStatus(campaign, "COMPLETED");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.ENDED);
    }

    // FR-F10.4: only ACTIVE counts. Once the creator submits proof the campaign is in review and the offer stops.
    @Test
    void theOfferStopsOnceTheCreatorsProofIsInReview() {
        Brand brand = brand("Hamra");
        long creator = creator();
        long campaign = draft(brand, creator);
        service.save(brand.id, campaign, minimal(20));
        setStatus(campaign, "ACTIVE");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.LIVE);

        setStatus(campaign, "PROOF_SUBMITTED");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.IN_REVIEW);
        setStatus(campaign, "CORRECTIONS_REQUESTED");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.IN_REVIEW);
        setStatus(campaign, "DISPUTED");
        assertThat(state(brand, campaign)).isEqualTo(OfferState.PAUSED);
    }

    // EEC-95 T24 / EEC-42: the real broker drives storefront eligibility and diner claim availability.
    @Test
    void consumingRemovalEndsTheOfferAndItsClaimsEvenAfterDuplicateAndStaleDelivery() throws Exception {
        Brand brand = brand("Hamra");
        long creator = creator();
        jdbc.update("UPDATE creator_profile SET storefront_slug = ? WHERE user_id = ?", "t24-" + creator, creator);
        long campaign = draft(brand, creator);
        long offer = service.save(brand.id, campaign, minimal(20)).id();
        jdbc.update("UPDATE campaign SET status = 'ACTIVE' WHERE id = ?", campaign);
        assertThat(service.listLiveForCreator(creator)).isEmpty();
        var claimRequest = post("/api/public/offers/{offerId}/claims", offer)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"phone":"+12025550123","consentAccepted":true}
                        """);
        var csrf = mvc.perform(claimRequest).andExpect(status().isForbidden()).andReturn()
                .getResponse().getCookie("XSRF-TOKEN");
        assertThat(csrf).isNotNull();
        claimRequest.cookie(csrf).header("X-XSRF-TOKEN", csrf.getValue());
        mvc.perform(claimRequest).andExpect(status().isNotFound());
        awaitConsumed(publishChange(brand, creator, campaign, "AWAITING_PAYMENT", "ACTIVE", 1));

        assertThat(state(brand, campaign)).isEqualTo(OfferState.LIVE);
        mvc.perform(get(InternalOffersV1.STOREFRONT_PATH, creator)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers.length()").value(1))
                .andExpect(jsonPath("$.offers[0].id").value(is(offer), Long.class));
        var issuedClaim = mvc.perform(claimRequest).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNUSED"))
                .andExpect(jsonPath("$.offer.restaurant").value("Karim Burgers"))
                .andReturn().getResponse();
        String token = JsonPath.read(issuedClaim.getContentAsString(), "$.qrToken");
        var getClaim = get("/api/public/claims").header("X-Claim-Token", token);
        mvc.perform(getClaim).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNUSED"));

        Instant removedAt = Instant.parse("2026-11-28T10:00:00Z");
        UUID removal = UUID.randomUUID();
        Message removed = changeMessage(removal, brand, creator, campaign, "ACTIVE", "REMOVED", 3, removedAt);
        rabbit.send(Exchanges.EVENTS, CampaignStatusChangedV1.TYPE, removed);
        awaitConsumed(removal);
        rabbit.send(Exchanges.EVENTS, CampaignStatusChangedV1.TYPE, removed);
        awaitConsumed(publishChange(brand, creator, campaign, "ACTIVE", "REMOVED", 3));
        awaitConsumed(publishChange(brand, creator, campaign, "AWAITING_PAYMENT", "ACTIVE", 2));

        assertThat(inboxCount(removal)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM campaign WHERE id = ?", String.class, campaign))
                .isEqualTo("ACTIVE");
        assertThat(jdbc.queryForMap("""
                SELECT status, campaign_version, changed_at = ?::timestamptz AS same_removal
                FROM offer_campaign_status WHERE campaign_id = ?
                """, removedAt.toString(), campaign))
                .containsEntry("status", "REMOVED").containsEntry("campaign_version", 3L)
                .containsEntry("same_removal", true);

        assertThat(state(brand, campaign)).isEqualTo(OfferState.ENDED);
        mvc.perform(get(InternalOffersV1.STOREFRONT_PATH, creator)
                        .header(InternalOffersV1.KEY_HEADER, "test-internal-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers").isEmpty());
        mvc.perform(claimRequest).andExpect(status().isConflict());
        mvc.perform(claimRequest.content("""
                {"phone":"+12025550124","consentAccepted":true}
                """)).andExpect(status().isConflict());
        mvc.perform(getClaim).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.qrToken").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_claim WHERE offer_id = ?", Long.class, offer))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROOF_SUBMITTED", "CANCELLED", "DISPUTED"})
    void leavingActiveAlsoTakesTheOfferOffTheStorefront(String newStatus) {
        Brand brand = brand("Hamra");
        long creator = creator();
        long campaign = draft(brand, creator);
        long offer = service.save(brand.id, campaign, minimal(20)).id();

        awaitConsumed(publishChange(brand, creator, campaign, "AWAITING_PAYMENT", "ACTIVE", 1));
        assertThat(service.listLiveForCreator(creator)).extracting(InternalOffersV1.LiveOffer::id)
                .containsExactly(offer);
        awaitConsumed(publishChange(brand, creator, campaign, "ACTIVE", newStatus, 2));
        assertThat(service.listLiveForCreator(creator)).isEmpty();
    }

    @Test
    void failingProjectionWriteRollsBackInboxAndIsRetriedBeforeDeadLettering() {
        Brand brand = brand("Hamra");
        long creator = creator();
        long campaign = draft(brand, creator);
        UUID invalid = UUID.randomUUID();
        rabbit.send(Exchanges.EVENTS, CampaignStatusChangedV1.TYPE,
                changeMessage(invalid, brand, creator, campaign, "ACTIVE", "REMOVED", 2, null));

        Message deadLetter = rabbit.receive(OFFER_EVENTS_QUEUE + ".dlq", 15_000);
        assertThat(deadLetter).isNotNull();
        assertThat(deadLetter.getMessageProperties().getMessageId()).isEqualTo(invalid.toString());
        assertThat(deadLetter.getMessageProperties().getHeaders()).containsEntry("x-flavors-attempt", 2);
        assertThat(inboxCount(invalid)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offer_campaign_status WHERE campaign_id = ?",
                Integer.class, campaign)).isZero();
    }

    // FR-F10.4
    @Test
    void anActiveOfferStopsAtItsExpiry() {
        Brand brand = brand("Hamra");
        long creator = creator();
        long campaign = draft(brand, creator);
        service.save(brand.id, campaign, minimal(20));
        setStatus(campaign, "ACTIVE");

        jdbc.update("UPDATE offer SET expires_at = ? WHERE campaign_id = ?",
                TEST_CLOCK.instant().minusSeconds(60).atOffset(ZoneOffset.UTC), campaign);

        assertThat(state(brand, campaign)).isEqualTo(OfferState.EXPIRED);
        assertThat(service.listLiveForCreator(creator)).isEmpty();
    }

    // ---- Helpers ----

    private UUID publishChange(Brand brand, long creator, long campaign, String from, String to, long version) {
        UUID id = UUID.randomUUID();
        rabbit.send(Exchanges.EVENTS, CampaignStatusChangedV1.TYPE,
                changeMessage(id, brand, creator, campaign, from, to, version, Instant.now()));
        return id;
    }

    private Message changeMessage(UUID id, Brand brand, long creator, long campaign, String from, String to,
                                  long version, Instant changedAt) {
        var payload = new CampaignStatusChangedV1(campaign, brand.id, creator, "Summer menu launch", from, to,
                version, changedAt);
        var envelope = new EventEnvelope<>(id, CampaignStatusChangedV1.TYPE, CampaignStatusChangedV1.VERSION, null,
                Instant.now(), "campaign", Long.toString(campaign), version, payload);
        return MessageBuilder.withBody(codec.encode(envelope)).setMessageId(id.toString())
                .setType(CampaignStatusChangedV1.TYPE).build();
    }

    private void awaitConsumed(UUID id) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(inboxCount(id)).isEqualTo(1));
    }

    private int inboxCount(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM inbox WHERE consumer = ? AND message_id = ?",
                Integer.class, OFFER_EVENTS_QUEUE, id);
    }

    private record Brand(long id, List<Long> branchIds) {
    }

    private void assertRefused(Brand brand, long campaign, OfferRequest request, String field) {
        assertThatThrownBy(() -> service.save(brand.id, campaign, request))
                .isInstanceOfSatisfying(OfferValidationException.class,
                        e -> assertThat(e.getErrors()).containsKey(field));
    }

    /** A discount and an expiry, the two fields without a default. */
    private static OfferRequest minimal(Integer discount) {
        return new OfferRequest(discount, TODAY.plusDays(7), null, null, null, null, null, null, null, null);
    }

    private static OfferRequest expiring(LocalDate expiresOn) {
        return new OfferRequest(20, expiresOn, null, null, null, null, null, null, null, null);
    }

    private static OfferRequest hours(String from, String to) {
        return new OfferRequest(20, TODAY.plusDays(7), null, from, to, null, null, null, null, null);
    }

    private static OfferRequest branches(List<Long> branchIds) {
        return new OfferRequest(20, TODAY.plusDays(7), null, null, null, false, branchIds, null, null, null);
    }

    private OfferState state(Brand brand, long campaign) {
        return service.get(brand.id, campaign).orElseThrow().state();
    }

    /** Campaign writes are fixture setup here. The campaign module tests its own creation and status transitions. */
    private long draft(Brand brand, Long creator) {
        return jdbc.queryForObject("""
                INSERT INTO campaign (brand_id, creator_id, name, price_offered_cents, start_date, last_posting_date)
                VALUES (?, ?, 'Summer menu launch', 25000, ?, ?) RETURNING id
                """, Long.class, brand.id, creator, TODAY.plusDays(1), TODAY.plusDays(20));
    }

    /** Sets up matching campaign and projection snapshots for tests of existing offer rules. */
    private void setStatus(long campaign, String status) {
        jdbc.update("UPDATE campaign SET status = ? WHERE id = ?", status, campaign);
        jdbc.update("""
                INSERT INTO offer_campaign_status (campaign_id, brand_id, creator_id, status, campaign_version, changed_at)
                SELECT id, brand_id, creator_id, status, state_version, updated_at FROM campaign WHERE id = ?
                ON CONFLICT (campaign_id) DO UPDATE SET status = EXCLUDED.status
                """, campaign);
    }

    /** One diner's claim, scanned at the till: the rows the redemption story (UC-F11.1) will write. */
    private void redeem(Brand brand, long creator, long campaign) {
        long offer = jdbc.queryForObject("SELECT id FROM offer WHERE campaign_id = ?", Long.class, campaign);
        long claim = jdbc.queryForObject("""
                INSERT INTO offer_claim (offer_id, phone_enc, phone_hash, consent_at, qr_token, status)
                VALUES (?, decode('00', 'hex'), ?, now(), ?, 'REDEEMED') RETURNING id
                """, Long.class, offer, UUID.randomUUID().toString(), UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO redemption (claim_id, offer_id, campaign_id, creator_id, brand_id, branch_id, bill_cents,
                                        discount_cents)
                VALUES (?, ?, ?, ?, ?, ?, 5000, 1000)
                """, claim, offer, campaign, creator, brand.id, brand.branchIds.get(0));
    }

    /** Returns once this many statements on the campaign table are blocked waiting for a lock. */
    private void awaitWaitingForCampaignLock(int statements) throws InterruptedException {
        for (int attempt = 0; attempt < 1000; attempt++) {
            Integer waiting = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query ILIKE '%from campaign%'
                    """, Integer.class);
            if (waiting != null && waiting >= statements) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the saves never waited for the campaign lock");
    }

    private static void execute(Connection connection, String sql, long id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.execute();
        }
    }

    private int offerCount(long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM offer WHERE campaign_id = ?", Integer.class, campaign);
    }

    private int audit(String action, long campaign) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = ? AND entity_type = 'campaign' "
                + "AND entity_id = ?", Integer.class, action, campaign);
    }

    private Brand brand(String... branchNames) {
        long id = jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role, status) VALUES (?, 'hash', 'BRAND', 'ACTIVE') RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com");
        jdbc.update("INSERT INTO brand (user_id, business_name, contact_person, phone) VALUES (?, 'Karim Burgers', 'K', "
                + "'+961 1')", id);
        List<Long> branchIds = new ArrayList<>();
        for (String name : branchNames) {
            branchIds.add(jdbc.queryForObject("INSERT INTO branch (brand_id, name, location) VALUES (?, ?, 'Beirut') "
                    + "RETURNING id", Long.class, id, name));
        }
        return new Brand(id, branchIds);
    }

    /** An approved, active creator: the only kind a campaign can be for. */
    private long creator() {
        long id = jdbc.queryForObject("""
                INSERT INTO app_user (email, password_hash, role, status) VALUES (?, 'hash', 'CREATOR', 'ACTIVE') RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com");
        jdbc.update("""
                INSERT INTO creator_profile (user_id, display_name, food_category, location, price_min_cents, price_max_cents,
                                             verification_status)
                VALUES (?, ?, 'Burgers', 'Beirut', 1000, 5000, 'APPROVED')
                """, id, "Creator " + id);
        return id;
    }
}
