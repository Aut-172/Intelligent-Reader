package reader.server.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AiResultRepositoryTest {
    private static EmbeddedPostgres postgres;
    private static AiResultRepository repository;
    private static JdbcTemplate jdbc;
    private static String previousWorkingDirectory;

    @BeforeAll
    static void startDatabase() throws Exception {
        Path temporary = Path.of("target", "embedded-ai-test").toAbsolutePath();
        previousWorkingDirectory = System.getProperty("ot.epg.working-dir");
        System.setProperty("ot.epg.working-dir", temporary.toString());
        postgres = EmbeddedPostgres.builder().setDataDirectory(
                        temporary.resolve("data-" + UUID.randomUUID()).toFile())
                .setLocaleConfig("locale", "C").start();
        DataSource database = postgres.getPostgresDatabase();
        Flyway.configure().dataSource(database).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(database);
        repository = new AiResultRepository(jdbc);
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (postgres != null) postgres.close();
        if (previousWorkingDirectory == null) System.clearProperty("ot.epg.working-dir");
        else System.setProperty("ot.epg.working-dir", previousWorkingDirectory);
    }

    @Test
    void persistsTerminalResultAndIsolatesAccount() {
        UUID id = UUID.randomUUID();
        byte[] digest = new byte[32];
        assertTrue(repository.insert(id, "account-a", "key-" + id, "req-1", digest,
                Instant.now().plusSeconds(3600)));
        assertFalse(repository.insert(UUID.randomUUID(), "account-a", "key-" + id, "req-1", digest,
                Instant.now().plusSeconds(3600)));
        assertNull(repository.get("account-b", id));
        assertTrue(repository.start(id));
        repository.complete(id, "{\"answer\":\"demo\",\"citationRefs\":[\"ev-1\"]}");
        assertEquals("completed", repository.get("account-a", id).status());
        assertEquals(3, repository.get("account-a", id).version());
        assertTrue(repository.get("account-a", id).answerJson().contains("demo"));
        repository.cancel("account-a", id);
        assertEquals("completed", repository.get("account-a", id).status());
        jdbc.update("UPDATE ai_request.query_result SET expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' "
                + "WHERE query_id = ?", id);
        repository.clearExpiredAnswers();
        assertNull(repository.get("account-a", id).answerJson());
    }

    @Test
    void recoversInterruptedWithoutResurrectingCancelled() {
        UUID failed = UUID.randomUUID();
        UUID cancelled = UUID.randomUUID();
        repository.insert(failed, "account-a", "key-" + failed, "req-2", new byte[32],
                Instant.now().plusSeconds(3600));
        repository.insert(cancelled, "account-a", "key-" + cancelled, "req-3", new byte[32],
                Instant.now().plusSeconds(3600));
        repository.cancel("account-a", cancelled);
        repository.recoverInterrupted();
        assertEquals("INTERRUPTED", repository.get("account-a", failed).errorClass());
        assertEquals("cancelled", repository.get("account-a", cancelled).status());
    }

    @Test
    void doesNotStartAnAlreadyExpiredQueuedQuery() {
        UUID id = UUID.randomUUID();
        assertTrue(repository.insert(id, "account-a", "key-" + id, "req-expired", new byte[32],
                Instant.now().minusSeconds(30)));

        assertFalse(repository.start(id));
        assertEquals("pending", repository.get("account-a", id).status());
        assertEquals(1, repository.get("account-a", id).version());
    }

    @Test
    void doesNotPersistAnInFlightAnswerAfterExpiry() throws Exception {
        assertLateAnswerNotStored(false);
    }

    @Test
    void cleanupCannotBeUndoneByAnInFlightAnswer() throws Exception {
        assertLateAnswerNotStored(true);
    }

    private static void assertLateAnswerNotStored(boolean cleanupBeforeCompletion) throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AiResultRepository observedRepository = new AiResultRepository(jdbc) {
            @Override
            public void complete(UUID id, String answerJson) {
                try {
                    super.complete(id, answerJson);
                } finally {
                    completed.countDown();
                }
            }
        };
        ModelAdapter adapter = request -> {
            started.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("adapter timed out");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(exception);
            }
            return Map.of("answer", "late synthetic answer");
        };
        AiQueryService service = new AiQueryService(observedRepository, adapter, new ObjectMapper(), true);
        String account = "expiry-" + UUID.randomUUID();
        try {
            UUID id = submit(service, account, "expiring-running");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertEquals(1, jdbc.update("UPDATE ai_request.query_result "
                    + "SET expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE query_id = ?", id));
            if (cleanupBeforeCompletion) service.clearExpiredAnswers();

            release.countDown();
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            AiResultRepository.QueryRow row = repository.get(account, id);
            assertEquals("running", row.status());
            assertEquals(2, row.version());
            assertNull(row.answerJson());
        } finally {
            release.countDown();
            service.stop();
        }
    }

    @Test
    void cancellationFreesTheQueueAndSignalsRunningGenerationWithoutStoringALateAnswer() throws Exception {
        String account = "cancel-" + UUID.randomUUID();
        var started = new CountDownLatch(2);
        var hold = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var replacementStarted = new CountDownLatch(1);
        var cancelledPendingRan = new AtomicBoolean();
        ModelAdapter adapter = request -> {
            if (request.question().startsWith("running")) {
                started.countDown();
                try {
                    hold.await();
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
            if (request.question().equals("cancel-pending")) cancelledPendingRan.set(true);
            if (request.question().equals("replacement")) replacementStarted.countDown();
            return Map.of("answer", "synthetic late answer");
        };
        var mapper = new ObjectMapper();
        var service = new AiQueryService(repository, adapter, mapper, true);
        var controller = new AiQueryController(service, new EvidenceValidator(), mapper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new AiErrors()).build();
        try {
            UUID running = submit(service, account, "running-one");
            submit(service, account, "running-two");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            UUID queued = submit(service, account, "cancel-pending");
            for (int index = 1; index < 32; index++) submit(service, account, "pending-" + index);
            UUID overflow = submit(service, account, "overflow");
            assertEquals("CAPACITY_EXCEEDED", repository.get(account, overflow).errorClass());

            String queuedUrl = "/api/v1/ai/queries/" + queued + "/cancel";
            mvc.perform(post(queuedUrl).principal(() -> "unrelated-account").header("Idempotency-Key", "cancel"))
                    .andExpect(status().isNotFound());
            mvc.perform(post(queuedUrl).principal(() -> account).header("Idempotency-Key", "cancel"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("cancelled"));
            UUID replacement = submit(service, account, "replacement");
            assertEquals("pending", repository.get(account, replacement).status());

            String runningUrl = "/api/v1/ai/queries/" + running;
            mvc.perform(post(runningUrl + "/cancel").principal(() -> account).header("Idempotency-Key", "cancel"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.cancelRequested").value(true));
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            assertTrue(replacementStarted.await(10, TimeUnit.SECONDS));
            assertFalse(cancelledPendingRan.get());
            mvc.perform(get(runningUrl).principal(() -> account)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("cancelled")).andExpect(jsonPath("$.answerSchema").doesNotExist());
            assertNull(repository.get(account, running).answerJson());
        } finally {
            hold.countDown();
            controller.stop();
            service.stop();
        }
    }

    private static UUID submit(AiQueryService service, String account, String name) {
        return service.create(account, name, new EvidenceValidator.ValidatedQuery(name, name, Set.of("ev-1"), new byte[32])).id();
    }

    @Test
    void httpCreatePollCancelUsesPersistedResult() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AiQueryService service = new AiQueryService(repository, new ModelAdapter.DeterministicDemo(), mapper, true);
        AiQueryController controller = new AiQueryController(service, new EvidenceValidator(), mapper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new AiErrors()).build();
        String version = "a".repeat(64);
        String key = "http-" + UUID.randomUUID();
        String body = """
                {"query":"private question","taskType":"question_answering","outputSchemaVersion":"1",
                 "clientRequestId":"%s","evidencePackage":{"schemaVersion":"1","policyVersion":"demo-v1",
                 "documentVersionRefs":["%s"],"snippets":[{"evidenceId":"ev-1","documentVersionRef":"%s",
                 "text":"private excerpt","locatorRef":"page-1"}],
                 "consentProof":{"granted":true,"revoked":false,"purpose":"ai_query","provider":"demo",
                 "policyVersion":"demo-v1","documentVersionRefs":["%s"],"expiresAt":"%s"}}}
                """.formatted(key, version, version, version, Instant.now().plusSeconds(600));
        try {
            String created = mvc.perform(post("/api/v1/ai/queries").principal(() -> "account-a")
                    .header("Idempotency-Key", key).contentType("application/json").content(body))
                    .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
            UUID id = UUID.fromString(mapper.readTree(created).path("queryId").asText());
            String url = "/api/v1/ai/queries/" + id;
            String reused = mvc.perform(post("/api/v1/ai/queries").principal(() -> "account-a")
                    .header("Idempotency-Key", key).contentType("application/json").content(body))
                    .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
            assertEquals(id.toString(), mapper.readTree(reused).path("queryId").asText());
            mvc.perform(post("/api/v1/ai/queries").principal(() -> "account-a")
                    .header("Idempotency-Key", key).contentType("application/json")
                    .content(body.replace("private excerpt", "changed excerpt")))
                    .andExpect(status().isConflict());
            JsonNode finalResult = null;
            for (int attempt = 0; attempt < 40; attempt++) {
                finalResult = mapper.readTree(mvc.perform(get(url).principal(() -> "account-a"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
                if ("completed".equals(finalResult.path("status").asText())) break;
                TimeUnit.MILLISECONDS.sleep(50);
            }
            assertEquals("completed", finalResult.path("status").asText());
            assertEquals("ev-1", finalResult.path("answerSchema").path("citationRefs").get(0).asText());
            assertFalse(repository.get("account-a", id).answerJson().contains("private"));
            MvcResult stream = mvc.perform(get(url + "/events").principal(() -> "account-a")
                    .accept("text/event-stream").header("Last-Event-ID", "2"))
                    .andExpect(request().asyncStarted()).andReturn();
            stream.getAsyncResult(3000);
            String events = mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertTrue(events.contains("generation.completed"));
            assertFalse(events.contains("private"));
            mvc.perform(get(url).principal(() -> "account-b")).andExpect(status().isNotFound());
            mvc.perform(post(url + "/cancel").principal(() -> "account-a")
                    .header("Idempotency-Key", "cancel-1")).andExpect(status().isOk());
            assertEquals("completed", repository.get("account-a", id).status());
        } finally {
            controller.stop();
            service.stop();
        }
    }
}
