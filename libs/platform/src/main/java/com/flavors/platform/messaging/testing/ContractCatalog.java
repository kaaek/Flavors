package com.flavors.platform.messaging.testing;

import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import tools.jackson.databind.JsonNode;

/**
 * Every versioned contract in {@code libs/contracts}, found by scanning the contract packages, so a new event, command or
 * internal DTO is picked up by the contract tests without anyone remembering to list it (EEC-95 P2c). Test support only:
 * nothing in a running service uses it.
 *
 * <p>Two kinds of contract:
 * <ul>
 *   <li>a <b>message</b>: a record in {@code events.v1} or {@code commands.v1} with a {@code TYPE} and a {@code VERSION},
 *       what travels on the broker inside an {@code EventEnvelope};</li>
 *   <li>an <b>internal DTO</b>: a record nested in an {@code Internal*V1} class, the JSON of an internal REST call.</li>
 * </ul>
 */
public final class ContractCatalog {

    /**
     * @param type        the record
     * @param sample      where its frozen sample lives under {@code contracts/} in the test resources, without the
     *                    extension: {@code events/PaymentEscrowHeldV1}, {@code internal/InternalCampaignsV1.Payability}
     * @param messageType the routing key / envelope type, or null for an internal DTO
     * @param version     the envelope schema version, or 0 for an internal DTO
     */
    public record Entry(Class<?> type, String sample, String messageType, int version) {

        public boolean isMessage() {
            return messageType != null;
        }

        public boolean isCommand() {
            return isMessage() && type.getPackageName().endsWith(".commands.v1");
        }

        public List<String> components() {
            return java.util.Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
        }
    }

    private static final String BASE = "com.flavors.contracts";

    private ContractCatalog() {
    }

    /** Events and commands, ordered by type. */
    public static List<Entry> messages() {
        List<Entry> found = new ArrayList<>();
        for (String pkg : List.of(BASE + ".events.v1", BASE + ".commands.v1")) {
            for (Class<?> type : classesIn(pkg)) {
                if (!type.isRecord()) {
                    continue;
                }
                String folder = pkg.contains(".events.") ? "events" : "commands";
                found.add(new Entry(type, folder + "/" + type.getSimpleName(), constant(type, "TYPE", String.class),
                        constant(type, "VERSION", Integer.class)));
            }
        }
        found.sort(Comparator.comparing(Entry::messageType));
        return found;
    }

    /** The records nested in the {@code Internal*V1} classes. */
    public static List<Entry> internal() {
        List<Entry> found = new ArrayList<>();
        for (Class<?> holder : classesIn(BASE + ".internal.v1")) {
            for (Class<?> nested : holder.getDeclaredClasses()) {
                if (nested.isRecord() && Modifier.isPublic(nested.getModifiers())) {
                    found.add(new Entry(nested, "internal/" + holder.getSimpleName() + "." + nested.getSimpleName(),
                            null, 0));
                }
            }
        }
        found.sort(Comparator.comparing(Entry::sample));
        return found;
    }

    public static List<Entry> all() {
        List<Entry> all = new ArrayList<>(messages());
        all.addAll(internal());
        return all;
    }

    public static Entry forType(String messageType) {
        return messages().stream().filter(e -> e.messageType().equals(messageType)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No contract for message type " + messageType));
    }

    /**
     * Fails unless the JSON object has exactly the fields of the record: none missing (a producer forgot one) and none
     * extra (a producer sends something the contract does not name). Nested objects are not descended into.
     */
    public static void assertExactShape(JsonNode json, Class<?> record) {
        Set<String> expected = new HashSet<>();
        for (RecordComponent c : record.getRecordComponents()) {
            expected.add(c.getName());
        }
        Set<String> actual = new HashSet<>();
        json.propertyNames().forEach(actual::add);
        if (!expected.equals(actual)) {
            Set<String> missing = new HashSet<>(expected);
            missing.removeAll(actual);
            Set<String> extra = new HashSet<>(actual);
            extra.removeAll(expected);
            throw new AssertionError(record.getSimpleName() + " does not have the fields of its contract: missing "
                    + missing + ", not in the contract " + extra);
        }
    }

    private static List<Class<?>> classesIn(String pkg) {
        var scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition definition) {
                return true;
            }
        };
        scanner.addIncludeFilter((reader, factory) -> true);
        List<Class<?>> classes = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(pkg)) {
            try {
                Class<?> type = Class.forName(definition.getBeanClassName());
                if (!type.getSimpleName().equals("package-info") && !type.isAnonymousClass()) {
                    classes.add(type);
                }
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
        classes.sort(Comparator.comparing(Class::getName));
        return classes;
    }

    @SuppressWarnings("unchecked")
    private static <T> T constant(Class<?> type, String name, Class<T> as) {
        try {
            return (T) type.getField(name).get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(type.getName() + " has no public static " + name
                    + ": every message record carries its TYPE and VERSION", e);
        }
    }
}
