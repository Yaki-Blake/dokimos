package dev.dokimos.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.dokimos.server.dto.v1.AddItemsRequest;
import dev.dokimos.server.dto.v1.RunDetails;
import dev.dokimos.server.entity.Experiment;
import dev.dokimos.server.entity.ExperimentRun;
import dev.dokimos.server.entity.ItemResult;
import dev.dokimos.server.entity.Project;
import dev.dokimos.server.repository.ExperimentRepository;
import dev.dokimos.server.repository.ExperimentRunRepository;
import dev.dokimos.server.repository.ItemResultRepository;
import dev.dokimos.server.repository.ProjectRepository;
import dev.dokimos.server.tenant.TenantScope;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Proves against a real PostgreSQL database that the cases of a run come back in the order the client
 * sent them, also when they share a {@code createdAt}. The server used to sort by {@code createdAt},
 * and the cases of one upload often carry the same timestamp, so their order came back random and a
 * diff that pairs cases by position compared the wrong ones. The cases are stored by the real
 * {@link RunService#addItems} in several batches, the way the Java client sends them.
 *
 * <p>Every stored row gets the same {@code createdAt} afterwards. Without the position the database
 * then falls back to the random UUID id for the order, so the test fails reliably without the fix.
 *
 * <p>Self-skips when Docker is unavailable, like {@link RunServiceDedupPostgresTest}, whose
 * {@code TestConfig} it reuses.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(RunServiceDedupPostgresTest.TestConfig.class)
class RunServiceItemOrderPostgresTest {

    private static final boolean DOCKER_AVAILABLE =
            DockerClientFactory.instance().isDockerAvailable();

    // Started eagerly in a static initializer (not @BeforeAll) so the container is running before the
    // Spring context is built. Only created when Docker is available so the class self-skips cleanly
    // otherwise.
    private static final PostgreSQLContainer postgres;

    static {
        if (DOCKER_AVAILABLE) {
            postgres = new PostgreSQLContainer("postgres:16-alpine");
            postgres.start();
        } else {
            postgres = null;
        }
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        if (!DOCKER_AVAILABLE) {
            // Context is never loaded because the @Test self-skips via assumeTrue, but the registry
            // callback still runs during setup, so register harmless placeholders.
            return;
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        // Flyway builds the production schema, including the position column, so the order runs against
        // the same schema as production.
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired
    private RunService runService;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ExperimentRepository experimentRepository;

    @Autowired
    private ExperimentRunRepository runRepository;

    @Autowired
    private ItemResultRepository itemResultRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    // NOT_SUPPORTED suspends the transaction @DataJpaTest wraps around the test method, so each
    // addItems call commits on its own like a real batch, and the position of the next batch is read
    // from committed rows.
    @Test
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void casesKeepTheSentOrderAcrossBatchesWhenTheyShareACreatedAt() {
        assumeTrue(DOCKER_AVAILABLE, "Docker is not available, skipping real-Postgres item order verification");

        Project project = projectRepository.save(new Project("item-order-project-" + UUID.randomUUID()));
        Experiment experiment = experimentRepository.save(new Experiment(project, "item-order-experiment"));
        ExperimentRun run = runRepository.save(new ExperimentRun(experiment, Map.of()));
        UUID runId = run.getId();
        TenantScope scope = TenantScope.unrestricted();

        List<String> firstBatch = List.of("q0", "q1", "q2", "q3");
        List<String> secondBatch = List.of("q4", "q5", "q6");
        List<String> thirdBatch = List.of("q7", "q8", "q9");

        runService.addItems(runId, request(firstBatch), "batch-1", scope);
        runService.addItems(runId, request(secondBatch), "batch-2", scope);
        // The client retries the second batch under its key. Nothing is stored, so the third batch
        // still continues right after the second one.
        runService.addItems(runId, request(secondBatch), "batch-2", scope);
        runService.addItems(runId, request(thirdBatch), "batch-3", scope);

        List<String> sent = new ArrayList<>(firstBatch);
        sent.addAll(secondBatch);
        sent.addAll(thirdBatch);

        // One upload gives its cases the same timestamp, which is what made the old order random. The
        // test runs outside a transaction, so the update brings its own.
        String giveEveryCaseTheSameCreatedAt =
                "UPDATE item_results SET created_at = TIMESTAMPTZ '2026-01-01 00:00:00+00' WHERE run_id = :runId";
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> entityManager
                .createNativeQuery(giveEveryCaseTheSameCreatedAt)
                .setParameter("runId", runId)
                .executeUpdate());

        Pageable unpaged = PageRequest.of(0, sent.size());
        RunDetails details = runService.getRunDetails(runId, unpaged, scope);

        // Run detail page, the gate comparison, and the diff all read the same order.
        assertThat(inputsOfDetails(details)).containsExactlyElementsOf(sent);
        assertThat(inputsOf(itemResultRepository.findByRunWithEvals(run))).containsExactlyElementsOf(sent);
        assertThat(inputsOf(itemResultRepository.findByRunIdWithEvals(runId))).containsExactlyElementsOf(sent);
        assertThat(itemResultRepository
                        .findByRunOrderByPositionAsc(run, unpaged)
                        .getContent())
                .extracting(ItemResult::getPosition)
                .containsExactlyElementsOf(
                        IntStream.range(0, sent.size()).boxed().toList());
    }

    private static AddItemsRequest request(List<String> inputs) {
        return new AddItemsRequest(inputs.stream()
                .map(input -> new AddItemsRequest.ItemData(
                        Map.of("input", input), Map.of("output", "a"), Map.of("output", "a"), List.of(), true))
                .toList());
    }

    private static List<String> inputsOf(List<ItemResult> items) {
        return items.stream().map(item -> (String) item.getInput().get("input")).toList();
    }

    private static List<String> inputsOfDetails(RunDetails details) {
        return details.items().getContent().stream()
                .map(item -> (String) item.input().get("input"))
                .toList();
    }
}
