package com.flavors.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Keeps the three money-and-delivery packages apart, so each can become its own service by a rename (EEC-95 P2).
 * <ul>
 *   <li>{@code com.flavors.campaign}: campaigns, offers/negotiation, proof review decisions, Timers A/B/C.</li>
 *   <li>{@code com.flavors.proof}: proof submission and evidence storage.</li>
 *   <li>{@code com.flavors.payment}: escrow, the payment-provider port and its adapters, payout, reconciliation.</li>
 * </ul>
 * A package may be used from outside only through its {@code api} sub-package (the facade interface and the plain records
 * and enums it speaks in). The known exceptions are listed below, with the reason, and are documented in
 * {@code docs/package-boundaries.md}. The lists can only shrink: a listed coupling that no longer exists fails the test
 * until it is removed from the list.
 */
class PackageBoundariesTest {

    private static final String ROOT = "com.flavors";
    private static final List<String> DOMAINS = List.of("campaign", "proof", "payment");

    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages(ROOT);

    /**
     * Known couplings between the three packages: the class that reaches past the published interface, and the
     * packages it reaches into.
     *
     * <ul>
     *   <li>{@code EscrowReleaseServiceImpl} (payment) decides release and freeze from the campaign row, the proof
     *       submissions and the review rows under the campaign lock. The decision belongs to campaign; the escrow rows
     *       it writes belong to payment. Splitting it means moving the checks into campaign and passing the facts in
     *       the command: not mechanical, left for P2 (design P0, S3 and S5).</li>
     *   <li>{@code EscrowPayoutServiceImpl} (payment) re-checks the same facts before each payout step and completes
     *       the campaign in the payout transaction. P2 turns this into the payout-confirmed event (design S4).</li>
     * </ul>
     */
    private static final Map<String, Set<String>> KNOWN_DOMAIN_COUPLINGS = Map.of(
            "com.flavors.payment.service.impl.EscrowReleaseServiceImpl",
            Set.of("com.flavors.campaign", "com.flavors.proof"),
            "com.flavors.payment.service.impl.EscrowPayoutServiceImpl",
            Set.of("com.flavors.campaign", "com.flavors.proof"));

    /**
     * Code that stays in the monolith outside the three packages and reads campaign data directly. Each of these
     * moves with its own service (offer, creator), where the read becomes an event replica or an API call; until then
     * they are frozen here, so no new class can join the list.
     */
    private static final Map<String, Set<String>> KNOWN_MONOLITH_COUPLINGS = Map.of(
            "com.flavors.service.impl.OfferServiceImpl", Set.of("com.flavors.campaign"),
            "com.flavors.service.impl.PortfolioServiceImpl", Set.of("com.flavors.campaign"),
            "com.flavors.service.impl.PortfolioViewServiceImpl", Set.of("com.flavors.campaign"),
            "com.flavors.service.impl.StorefrontService", Set.of("com.flavors.campaign"),
            "com.flavors.mapper.OfferMapper", Set.of("com.flavors.campaign"),
            "com.flavors.mapper.PortfolioMapper", Set.of("com.flavors.campaign"),
            "com.flavors.mapper.CreatorPortfolioMapper", Set.of("com.flavors.campaign"));

    /**
     * Repository queries (JPQL) that join an entity of another package. They are not Java dependencies, so the checks
     * above cannot see them. Each one becomes a payment-local or campaign-local query when the data is split (P2/P3).
     */
    private static final Set<String> KNOWN_QUERY_COUPLINGS = Set.of(
            "CampaignRepository.findOverdueProofCampaignIds",
            "ProofReviewRepository.findApprovedReleaseCandidates",
            "ProofReviewRepository.findByCampaignId",
            "EscrowReleaseOperationRepository.findDuePayoutIds",
            "PaymentTransactionRepository.findReferencesToReconcile");

    @Test
    void campaignProofAndPaymentOnlyUseEachOthersApi() {
        List<String> violations = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (JavaClass origin : CLASSES) {
            String from = domainOf(origin);
            if (from == null) {
                continue;
            }
            for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                String to = domainOf(dependency.getTargetClass());
                if (to == null || to.equals(from) || isApi(dependency.getTargetClass(), to)) {
                    continue;
                }
                String allowedKey = allowed(KNOWN_DOMAIN_COUPLINGS, origin, dependency.getTargetClass());
                if (allowedKey != null) {
                    used.add(allowedKey);
                } else {
                    violations.add(describe(origin, dependency));
                }
            }
        }
        assertThat(violations)
                .as("""
                        A class in campaign, proof or payment reached into another one of them. Go through its api package \
                        (CampaignFacade, ProofFacade, PaymentFacade) instead, or add a facade method. See docs/package-boundaries.md""")
                .isEmpty();
        assertThat(used).as("A listed coupling no longer exists: remove it from KNOWN_DOMAIN_COUPLINGS")
                .isEqualTo(pairs(KNOWN_DOMAIN_COUPLINGS));
    }

    @Test
    void restOfTheMonolithDoesNotReachIntoThePackagesBeyondTheFrozenList() {
        List<String> violations = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (JavaClass origin : CLASSES) {
            if (domainOf(origin) != null || !origin.getPackageName().startsWith(ROOT)) {
                continue;
            }
            for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                String to = domainOf(dependency.getTargetClass());
                if (to == null || isApi(dependency.getTargetClass(), to)) {
                    continue;
                }
                String allowedKey = allowed(KNOWN_MONOLITH_COUPLINGS, origin, dependency.getTargetClass());
                if (allowedKey != null) {
                    used.add(allowedKey);
                } else {
                    violations.add(describe(origin, dependency));
                }
            }
        }
        assertThat(violations)
                .as("Code outside campaign, proof and payment must use their api package. See docs/package-boundaries.md")
                .isEmpty();
        assertThat(used).as("A listed coupling no longer exists: remove it from KNOWN_MONOLITH_COUPLINGS")
                .isEqualTo(pairs(KNOWN_MONOLITH_COUPLINGS));
    }

    @Test
    void apiPackagesExposeNoEntitiesRepositoriesOrServices() {
        List<String> violations = new ArrayList<>();
        for (JavaClass origin : CLASSES) {
            String domain = domainOf(origin);
            if (domain == null || !isApi(origin, domain)) {
                continue;
            }
            for (Dependency dependency : origin.getDirectDependenciesFromSelf()) {
                JavaClass target = dependency.getTargetClass();
                if (domain.equals(domainOf(target)) && !isApi(target, domain)) {
                    violations.add(describe(origin, dependency));
                }
            }
        }
        assertThat(violations).as("The api package must stand alone: only plain types, no internals").isEmpty();
    }

    @Test
    void repositoryQueriesJoinOtherPackagesOnlyWhereListed() {
        Map<String, String> entityDomain = new java.util.HashMap<>();
        for (JavaClass c : CLASSES) {
            String domain = domainOf(c);
            if (domain != null && c.getPackageName().endsWith(".entity")) {
                entityDomain.put(c.getSimpleName(), domain);
            }
        }
        Pattern word = Pattern.compile("\\b[A-Z]\\w+\\b");
        Set<String> found = new TreeSet<>();
        for (JavaClass repository : CLASSES) {
            String domain = domainOf(repository);
            if (domain == null || !repository.getPackageName().endsWith(".repository")) {
                continue;
            }
            for (JavaMethod method : repository.getMethods()) {
                var query = method.tryGetAnnotationOfType("org.springframework.data.jpa.repository.Query");
                if (query.isEmpty()) {
                    continue;
                }
                // Drop fully qualified enum constants (com.flavors.x.Y.Z): they name a type, not an entity being joined.
                String jpql = String.valueOf(query.get().get("value").orElse("")).replaceAll("com\\.flavors[\\w.]*", "");
                Matcher matcher = word.matcher(jpql);
                while (matcher.find()) {
                    String other = entityDomain.get(matcher.group());
                    if (other != null && !other.equals(domain)) {
                        found.add(repository.getSimpleName() + "." + method.getName());
                    }
                }
            }
        }
        assertThat(found).as("Repository queries that join another package's entities. See docs/package-boundaries.md")
                .isEqualTo(new TreeSet<>(KNOWN_QUERY_COUPLINGS));
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private static String domainOf(JavaClass javaClass) {
        String pkg = javaClass.getPackageName();
        for (String domain : DOMAINS) {
            String base = ROOT + "." + domain;
            if (pkg.equals(base) || pkg.startsWith(base + ".")) {
                return domain;
            }
        }
        return null;
    }

    private static boolean isApi(JavaClass javaClass, String domain) {
        String api = ROOT + "." + domain + ".api";
        return javaClass.getPackageName().equals(api) || javaClass.getPackageName().startsWith(api + ".");
    }

    /** "origin -> package" when the origin class (or a class nested in it) may reach into the target's package. */
    private static String allowed(Map<String, Set<String>> table, JavaClass origin, JavaClass target) {
        String outer = origin.getName().split("\\$")[0];
        for (String prefix : table.getOrDefault(outer, Set.of())) {
            if (target.getPackageName().equals(prefix) || target.getPackageName().startsWith(prefix + ".")) {
                return outer + " -> " + prefix;
            }
        }
        return null;
    }

    private static Set<String> pairs(Map<String, Set<String>> table) {
        Set<String> all = new HashSet<>();
        table.forEach((origin, prefixes) -> prefixes.forEach(prefix -> all.add(origin + " -> " + prefix)));
        return all;
    }

    private static String describe(JavaClass origin, Dependency dependency) {
        return origin.getName() + " -> " + dependency.getTargetClass().getName() + " (" + dependency.getDescription() + ")";
    }
}
