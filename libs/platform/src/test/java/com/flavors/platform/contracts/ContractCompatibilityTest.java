package com.flavors.platform.contracts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.flavors.contracts.EventEnvelope;
import com.flavors.contracts.Exchanges;
import com.flavors.platform.messaging.testing.ContractCatalog;
import com.flavors.platform.messaging.testing.ContractCatalog.Entry;
import com.flavors.platform.outbox.EventCodec;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Contract tests for the versioned events, commands and internal DTOs of {@code libs/contracts} (EEC-95 P2c).
 *
 * <p>Producer and consumer are different services deployed at different times, so the JSON between them is the contract.
 * Each contract has a frozen sample under {@code src/test/resources/contracts}: the exact JSON a v1 producer writes. The
 * tests tie the Java records to those samples from both sides:
 * <ul>
 *   <li><b>the producer side</b>: what the current code writes is exactly the frozen sample (same fields, same JSON
 *       types). A removed, renamed or retyped field fails here, and so does an added one: the design's rule is "add fields
 *       only", and adding one means extending the sample, so the change is a visible decision;</li>
 *   <li><b>the consumer side</b>: what a v1 producer wrote is still readable (read strictly, so a field the code no longer
 *       knows fails), a consumer built before a field was added ignores it, and a consumer reads a message that predates
 *       an added optional field.</li>
 * </ul>
 * The mapper is the one Spring Boot builds for the services (the one the outbox and the consumers use), so what is proven
 * here is what runs in production.
 */
class ContractCompatibilityTest {

    private static final JsonMapper SERVICES = servicesMapper();
    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    static Stream<Entry> everyContract() {
        return ContractCatalog.all().stream();
    }

    static Stream<Entry> everyMessage() {
        return ContractCatalog.messages().stream();
    }

    @Test
    void theCatalogFindsTheContractsAndEachHasOneFrozenSampleAndNoSampleIsOrphaned() throws IOException {
        List<Entry> all = ContractCatalog.all();
        assertThat(all).hasSizeGreaterThan(25);
        Set<String> samples = new HashSet<>();
        for (Entry entry : all) {
            assertThat(samples.add(entry.sample())).as("two contracts share the sample " + entry.sample()).isTrue();
            assertThat(sample(entry)).as("frozen sample of " + entry.type().getSimpleName()).isNotNull();
        }
        // The other direction: a sample whose contract was deleted would keep passing by itself, so it is reported.
        for (String folder : List.of("events", "commands", "internal")) {
            for (String file : names(folder)) {
                assertThat(samples).as("sample " + folder + "/" + file + " has no contract").contains(folder + "/" + file);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyContract")
    void whatTheProducerWritesIsExactlyTheFrozenSample(Entry entry) throws IOException {
        JsonNode frozen = sample(entry);

        Object decoded = STRICT.treeToValue(frozen, entry.type()); // the sample is a complete v1 message
        JsonNode written = onTheWire(decoded);

        assertThat((Object) written).as("%s as the services write it, against %s", entry.type().getSimpleName(), entry.sample())
                .isEqualTo(frozen);
        ContractCatalog.assertExactShape(frozen, entry.type());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyContract")
    void aConsumerBuiltBeforeAFieldWasAddedIgnoresIt(Entry entry) throws IOException {
        ObjectNode future = ((ObjectNode) sample(entry)).deepCopy();
        future.put("fieldAddedInALaterMinorVersion", "x");
        future.putObject("anotherOne").put("nested", 1);

        Object decoded = SERVICES.treeToValue(future, entry.type());

        assertThat((Object) onTheWire(decoded)).isEqualTo(sample(entry));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyContract")
    void aConsumerReadsAMessageThatPredatesAnOptionalField(Entry entry) throws Exception {
        for (RecordComponent component : entry.type().getRecordComponents()) {
            if (component.getType().isPrimitive()) {
                continue; // a primitive is required by the contract: it can never be added later without a default
            }
            ObjectNode old = ((ObjectNode) sample(entry)).deepCopy();
            old.remove(component.getName());

            Object decoded = SERVICES.treeToValue(old, entry.type());

            Object value = component.getAccessor().invoke(decoded) == null ? null : "present";
            assertThat(value).as("%s.%s when the producer did not send it", entry.type().getSimpleName(),
                    component.getName()).isNull();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyMessage")
    void aMessageTravelsInTheEnvelopeAndComesBackEqual(Entry entry) throws IOException {
        EventCodec codec = new EventCodec(SERVICES);
        Object payload = STRICT.treeToValue(sample(entry), entry.type());
        UUID id = UUID.fromString("0b0d6f5e-5a54-5d49-9e0a-3f8d6a4f1c11");
        var envelope = new EventEnvelope<>(id, entry.messageType(), entry.version(), "req-1",
                Instant.parse("2026-11-28T10:00:00Z"), "campaign", "11", 5L, payload);

        EventEnvelope<?> back = codec.decode(codec.encode(envelope), entry.type());

        assertThat(back).isEqualTo(envelope);
    }

    @Test
    void theEnvelopeWireFormatIsFrozen() throws IOException {
        var envelope = new EventEnvelope<>(UUID.fromString("0b0d6f5e-5a54-5d49-9e0a-3f8d6a4f1c11"), "template.ping", 1,
                "req-1", Instant.parse("2026-11-28T10:00:00Z"), "campaign", "11", 5L, "x");

        JsonNode wire = onTheWire(envelope);

        assertThat((Object) wire).isEqualTo(resource("contracts/envelope.json"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyMessage")
    void aMessageTypeIsNamedByItsKindAndItsClassCarriesItsVersion(Entry entry) {
        assertThat(entry.messageType()).matches("[a-z]+(\\.[a-z]+(-[a-z]+)*)+");
        assertThat(entry.version()).isEqualTo(1);
        assertThat(entry.type().getSimpleName()).endsWith("V" + entry.version());
        // Commands (and only commands) go to the commands exchange, which is what routes them to their one executor.
        assertThat(entry.messageType().contains(Exchanges.COMMAND_MARKER)).isEqualTo(entry.isCommand());
        assertThat(Exchanges.forType(entry.messageType()))
                .isEqualTo(entry.isCommand() ? Exchanges.COMMANDS : Exchanges.EVENTS);
        if (entry.isCommand()) {
            assertThat(entry.messageType()).startsWith("payment.cmd.");
        }
    }

    @Test
    void everyMessageTypeIsUniqueAndNoMessageIsSilentlyMissingAField() {
        Set<String> types = new HashSet<>();
        for (Entry entry : ContractCatalog.messages()) {
            assertThat(types.add(entry.messageType())).as("duplicate type " + entry.messageType()).isTrue();
            // A command is level-triggered and version-gated: payment drops it when it is not newer than what it applied.
            if (entry.isCommand()) {
                assertThat(entry.components()).as(entry.type().getSimpleName()).contains("campaignId", "campaignVersion");
            }
        }
    }

    @Test
    void theStrictReaderWouldReallyRefuseABrokenMessage() throws IOException {
        // Guards the guard: if the strict mapper ever stopped being strict, "readable" above would prove nothing.
        ObjectNode broken = ((ObjectNode) resource("contracts/events/PaymentEscrowHeldV1.json")).deepCopy();
        broken.remove("escrowId");
        assertThatThrownBy(() -> STRICT.treeToValue(broken, com.flavors.contracts.events.v1.PaymentEscrowHeldV1.class))
                .isInstanceOf(Exception.class);
        ObjectNode extra = ((ObjectNode) resource("contracts/events/PaymentEscrowHeldV1.json")).deepCopy();
        extra.put("surprise", 1);
        assertThatThrownBy(() -> STRICT.treeToValue(extra, com.flavors.contracts.events.v1.PaymentEscrowHeldV1.class))
                .isInstanceOf(Exception.class);
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private static JsonMapper servicesMapper() {
        JsonMapper[] mapper = new JsonMapper[1];
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .run(context -> mapper[0] = context.getBean(JsonMapper.class));
        return mapper[0];
    }

    /** What a producer puts on the wire, read back the way a consumer parses it (so numbers compare by value). */
    private static JsonNode onTheWire(Object value) {
        return STRICT.readTree(SERVICES.writeValueAsBytes(value));
    }

    private static JsonNode sample(Entry entry) throws IOException {
        return resource("contracts/" + entry.sample() + ".json");
    }

    private static JsonNode resource(String path) throws IOException {
        try (InputStream in = ContractCompatibilityTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as("test resource " + path + " (the frozen sample)").isNotNull();
            return STRICT.readTree(in);
        }
    }

    private static List<String> names(String folder) throws IOException {
        var resources = new org.springframework.core.io.support.PathMatchingResourcePatternResolver()
                .getResources("classpath:contracts/" + folder + "/*.json");
        return java.util.Arrays.stream(resources).map(r -> r.getFilename().replaceAll("\\.json$", "")).toList();
    }
}
