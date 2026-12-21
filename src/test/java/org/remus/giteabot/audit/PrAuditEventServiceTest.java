package org.remus.giteabot.audit;

import org.junit.jupiter.api.Test;
import org.remus.giteabot.audit.entity.PrAuditEvent;
import org.remus.giteabot.audit.model.ActorType;
import org.remus.giteabot.audit.model.AuditEventType;
import org.remus.giteabot.util.Digests;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
@Sql(statements = "DELETE FROM pr_audit_events", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
class PrAuditEventServiceTest {

    @Autowired
    private PrAuditEventService auditService;

    @Autowired
    private PrAuditEventRepository auditRepository;

    @Test
    void shouldEmitAndPersistAuditEvent() {
        auditService.record(PrAuditEvent.builder()
                .eventType(AuditEventType.PR_WORKFLOW_RUN_STARTED)
                .eventTimestamp(Instant.now())
                .botId(1L).repoOwner("emitter").repoName("repo-a").prNumber(1L)
                .actorType(ActorType.SYSTEM.name()).actorId("test")
                .eventPayloadJson(PrAuditEventService.toJson(Map.of("workflow_key", "review")))
                .build());

        List<PrAuditEvent> events = auditRepository.findAll(Sort.by("id"));
        assertThat(events).hasSize(1);
        PrAuditEvent event = events.getFirst();
        assertThat(event.getEventType()).isEqualTo(AuditEventType.PR_WORKFLOW_RUN_STARTED);
        assertThat(event.getHash()).isNotNull().hasSize(64);
        assertThat(event.getPreviousHash()).isNull();
    }

    @Test
    void shouldProduceDeterministicHash() {
        String hash1 = PrAuditEventService.computeHash("TEST", Instant.EPOCH, "{\"a\":\"1\"}", null);
        String hash2 = PrAuditEventService.computeHash("TEST", Instant.EPOCH, "{\"a\":\"1\"}", null);
        assertThat(hash1).isEqualTo(hash2);
    }

    @Test
    void shouldChainHashesAcrossEvents() {
        auditService.record(PrAuditEvent.builder()
                .eventType(AuditEventType.PR_WORKFLOW_RUN_STARTED)
                .eventTimestamp(Instant.now())
                .botId(1L).repoOwner("chainer").repoName("repo-b").prNumber(1L)
                .actorType(ActorType.SYSTEM.name()).actorId("test")
                .build());

        auditService.record(PrAuditEvent.builder()
                .eventType(AuditEventType.PR_WORKFLOW_STEP_APPENDED)
                .eventTimestamp(Instant.now())
                .botId(1L).repoOwner("chainer").repoName("repo-b").prNumber(1L)
                .actorType(ActorType.SYSTEM.name()).actorId("test")
                .eventPayloadJson(PrAuditEventService.toJson(Map.of("step", 1)))
                .build());

        List<PrAuditEvent> events = auditRepository.findAll(Sort.by("id"));
        assertThat(events).hasSize(2);
        assertThat(events.get(0).getPreviousHash()).isNull();
        assertThat(events.get(1).getPreviousHash()).isEqualTo(events.get(0).getHash());
    }

    @Test
    void shouldEmitStepEventWithStepMetadata() {
        auditService.record(PrAuditEvent.builder()
                .eventType(AuditEventType.PR_WORKFLOW_STEP_APPENDED)
                .eventTimestamp(Instant.now())
                .botId(1L).repoOwner("stepper").repoName("repo-e").prNumber(1L)
                .actorType(ActorType.SYSTEM.name()).actorId("test")
                .eventPayloadJson(PrAuditEventService.toJson(Map.of("run_id", 46L, "step_order", 0)))
                .stepIndex(0).stepName("fetch-diff").stepStatus("INFO")
                .build());

        List<PrAuditEvent> events = auditRepository.findAll(Sort.by("id"));
        assertThat(events).hasSize(1);
        PrAuditEvent e = events.getFirst();
        assertThat(e.getStepIndex()).isEqualTo(0);
        assertThat(e.getStepName()).isEqualTo("fetch-diff");
        assertThat(e.getStepStatus()).isEqualTo("INFO");
    }

    @Test
    void shouldRecordFindingDispositionsAndGroundingWarnings() throws Exception {
        PrAuditEventRepository repository = mock(PrAuditEventRepository.class);
        List<PrAuditEvent> persisted = new ArrayList<>();
        when(repository.findTopByRunIdOrderByIdDesc(77L))
                .thenAnswer(invocation -> persisted.isEmpty() ? null : persisted.getLast());
        when(repository.save(any(PrAuditEvent.class))).thenAnswer(invocation -> {
            PrAuditEvent event = invocation.getArgument(0);
            persisted.add(event);
            return event;
        });
        PrAuditEventService service = new PrAuditEventService(repository);
        String longQuote = "quoted source ".repeat(20);
        AuditEventType[] dispositionTypes = {
                AuditEventType.FINDING_DROPPED,
                AuditEventType.FINDING_HELD,
                AuditEventType.FINDING_WITHDRAWN
        };

        for (int i = 0; i < dispositionTypes.length; i++) {
            String quote = i == 0 ? longQuote : "quoted source";
            service.recordFindingDisposition(auditContext(), dispositionTypes[i],
                    "finding-" + i, "src/Main.java", "RIGHT", 17, quote,
                    "HIGH", "correctness", "QUOTE", "quote not found", "head-sha", "base-sha");
        }
        for (String reason : List.of("config fallback", "unparseable output", "lease lost")) {
            service.recordGroundingWarning(auditContext(), "GROUNDING", reason, "head-sha", "base-sha");
        }

        assertThat(persisted).hasSize(6);
        ObjectMapper mapper = new ObjectMapper();
        for (int i = 0; i < dispositionTypes.length; i++) {
            PrAuditEvent event = persisted.get(i);
            JsonNode payload = mapper.readTree(event.getEventPayloadJson());
            assertThat(event.getEventType()).isEqualTo(dispositionTypes[i]);
            assertThat(event.getRunId()).isEqualTo(77L);
            assertThat(payload.size()).isEqualTo(12);
            for (String key : List.of("findingId", "path", "side", "line", "quoteHash", "quotePreview",
                    "severity", "category", "stage", "reason", "headSha", "effectiveBaseSha")) {
                assertThat(payload.has(key)).isTrue();
            }
            assertThat(payload.get("findingId").asString()).isEqualTo("finding-" + i);
            assertThat(payload.get("reason").asString()).isEqualTo("quote not found");
            if (i == 0) {
                assertThat(payload.get("quoteHash").asString()).isEqualTo(Digests.sha256Hex(longQuote));
                assertThat(payload.get("quotePreview").asString()).hasSize(200);
            }
        }
        for (int i = 3; i < persisted.size(); i++) {
            PrAuditEvent event = persisted.get(i);
            JsonNode payload = mapper.readTree(event.getEventPayloadJson());
            assertThat(event.getEventType()).isEqualTo(AuditEventType.GROUNDING_WARNING);
            assertThat(payload.get("reason").asString())
                    .isEqualTo(List.of("config fallback", "unparseable output", "lease lost").get(i - 3));
        }
        for (int i = 0; i < persisted.size(); i++) {
            PrAuditEvent event = persisted.get(i);
            assertThat(event.getHash()).hasSize(64);
            assertThat(event.getPreviousHash()).isEqualTo(i == 0 ? null : persisted.get(i - 1).getHash());
        }
    }

    private static PrAuditEvent auditContext() {
        return PrAuditEvent.builder()
                .botId(1L).repoOwner("auditor").repoName("repo").prNumber(2L).runId(77L)
                .actorType(ActorType.BOT.name()).actorId("grounding")
                .build();
    }
}
