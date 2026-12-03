package org.remus.giteabot.prworkflow.review;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.remus.giteabot.ai.AiClient;
import org.remus.giteabot.ai.model.AiMessage;
import org.remus.giteabot.config.ReviewConfigProperties;
import org.remus.giteabot.event.model.WebhookPayload;
import org.remus.giteabot.repository.RepositoryApiClient;
import org.remus.giteabot.repository.gitea.model.GiteaReview;
import org.remus.giteabot.repository.gitea.model.GiteaReviewComment;
import org.remus.giteabot.repository.model.CommentId;
import org.remus.giteabot.session.SessionService;
import org.remus.giteabot.session.entity.ReviewSession;

import org.remus.giteabot.audit.PrAuditEventService;
import org.remus.giteabot.review.grounding.*;
import org.remus.giteabot.review.state.*;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
class CodeReviewServiceTest {

    @Mock
    private RepositoryApiClient repositoryClient;

    @Mock
    private AiClient aiClient;

    @Mock
    private SessionService sessionService;

    private static final String TEST_PROMPT = "test prompt";
    private static final String SESSION_PROMPT_KEY = "system-prompt:1";
    private static final String REVIEW_PROMPT = TEST_PROMPT + ReviewOutputInstructions.standard();

    /** The account the bot's integration authenticates as, whatever the owner. */
    private static final java.util.function.Function<String, org.remus.giteabot.repository.model.RepositoryUser> BOT_ACCOUNT =
            owner -> new org.remus.giteabot.repository.model.RepositoryUser("1", "ai_bot", null, null);

    private CodeReviewService codeReviewService;

    @BeforeEach
    void setUp() {
        lenient().when(leases.acquire(1L, "testowner", "testrepo", 1L)).thenReturn(lease);
        lenient().when(priors.load(repositoryClient, lease, "review", "ai_bot"))
                .thenReturn(new PriorFindingsDigest(List.of(), true, null));
        lenient().when(checks.check(anyList(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            List<DoubleCheckService.Candidate> candidates = inv.getArgument(0);
            return candidates.stream().collect(Collectors.toMap(c -> c.finding().id(),
                    c -> new DoubleCheckService.DoubleCheckOutcome(DoubleCheckService.Verdict.KEEP, "verified")));
        });
        codeReviewService = new CodeReviewService(repositoryClient, aiClient,
                sessionService, BOT_ACCOUNT, new ReviewConfigProperties(), SESSION_PROMPT_KEY, TEST_PROMPT,
                120000, 8, 60000, "");
    }

    @Test
    void reviewPullRequest_postsReview() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("diff --git a/file.txt b/file.txt\n+new line");
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString()))
                .thenReturn("{\"summary\": \"Looks good!\", \"findings\": []}");

        codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed();

        verify(repositoryClient).postReviewReturningId(
                eq("testowner"), eq("testrepo"), eq(1L), contains("Looks good!"), eq(PostReviewAction.NONE));
        verify(sessionService).getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY);
        verify(sessionService, times(2)).addMessage(any(), anyString(), anyString());
    }

    @Test
    void reviewPullRequest_aiFailurePropagatesAndPostsNothing() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("diff --git a/file.txt b/file.txt\n+new line");
        when(aiClient.submitReviewPrompt(eq(TEST_PROMPT), isNull(), anyString()))
                .thenThrow(new IllegalStateException("HTTP 429"));

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> codeReviewService.reviewPullRequest(payload, null));

        assertEquals("All 1 chunk(s) failed during review", thrown.getMessage());
        verify(repositoryClient, never()).postReviewComment(anyString(), anyString(), anyLong(), anyString());
        verify(sessionService, never()).addMessage(any(), anyString(), anyString());
    }

    @Test
    void reviewPullRequest_existingSession_aiFailurePropagatesAndPostsNothing() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Previous question");
        session.addMessage("assistant", "Previous answer");
        IllegalStateException aiFailure = new IllegalStateException("HTTP 429");
        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L)).thenReturn("new diff content");
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull())).thenThrow(aiFailure);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> codeReviewService.reviewPullRequest(payload, null));

        assertEquals(aiFailure, thrown);
        verify(repositoryClient, never()).postReviewComment(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void reviewPullRequest_excludedFilePatterns_stripsMatchingFilesFromDiff() {
        codeReviewService = new CodeReviewService(repositoryClient, aiClient,
                sessionService, BOT_ACCOUNT, new ReviewConfigProperties(), SESSION_PROMPT_KEY, TEST_PROMPT,
                120000, 8, 60000, "package-lock.json, *.min.js");
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("""
                        diff --git a/package-lock.json b/package-lock.json
                        +noise
                        diff --git a/src/Foo.java b/src/Foo.java
                        +int x = 1;
                        diff --git a/web/app.min.js b/web/app.min.js
                        +minified
                        """);
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString()))
                .thenReturn("Looks good!");

        codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed();

        ArgumentCaptor<String> userMessage = ArgumentCaptor.forClass(String.class);
        verify(aiClient).submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), userMessage.capture());
        String sentToAi = userMessage.getValue();
        assertTrue(sentToAi.contains("src/Foo.java"), "kept file should reach the AI");
        assertFalse(sentToAi.contains("package-lock.json"), "excluded exact filename should be stripped");
        assertFalse(sentToAi.contains("app.min.js"), "excluded glob match should be stripped");
    }

    @Test
    void reviewPullRequest_emptyDiff_skipsReview() {
        WebhookPayload payload = createTestPayload();

        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("");

        codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed();

        verify(aiClient, never()).submitReviewPrompt(anyString(), anyString(), anyString());
        verify(repositoryClient, never()).postReview(anyString(), anyString(), anyLong(), anyString(), any());
    }

    @Test
    void reviewPullRequest_withPromptName_usesConfiguredBotPrompt() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, "security");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("diff --git a/file.txt b/file.txt\n+new line");
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString()))
                .thenReturn("{\"summary\": \"Bot prompt used.\", \"findings\": []}");

        codeReviewService.runReview(payload, "security", 1L, false, null, ReviewFence.NONE).reviewed();

        verify(repositoryClient).postReviewReturningId(
                eq("testowner"), eq("testrepo"), eq(1L), contains("Bot prompt used."), eq(PostReviewAction.NONE));
    }

    @Test
    void reviewPullRequest_withConfiguredSystemPrompt_usesBotPrompt() {
        codeReviewService = new CodeReviewService(repositoryClient, aiClient,
                sessionService, BOT_ACCOUNT, new ReviewConfigProperties(), SESSION_PROMPT_KEY, "Configured review prompt",
                120000, 8, 60000, "");
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("diff --git a/file.txt b/file.txt\n+new line");
        when(aiClient.submitReviewPrompt(eq("Configured review prompt" + ReviewOutputInstructions.standard()), isNull(), anyString()))
                .thenReturn("{\"summary\": \"Configured prompt used.\", \"findings\": []}");

        codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed();

        verify(repositoryClient).postReviewReturningId(
                eq("testowner"), eq("testrepo"), eq(1L), contains("Configured prompt used."), eq(PostReviewAction.NONE));
    }

    @Test
    void reviewPullRequest_existingSessionUsesFreshChunksWithoutHistory() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "old diff must not be replayed");
        session.addMessage("assistant", "old fabricated finding");
        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L)).thenReturn("new diff content");
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString()))
                .thenReturn("{\"summary\":\"Fresh review\",\"findings\":[]}");

        assertTrue(codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed());

        ArgumentCaptor<String> input = ArgumentCaptor.forClass(String.class);
        verify(aiClient).submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), input.capture());
        assertTrue(input.getValue().contains("new diff content"));
        assertFalse(input.getValue().contains("old diff"));
        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), any());
        verify(sessionService, never()).toAiMessages(any());
        verify(sessionService).addMessage(eq(session), eq("assistant"), contains("Fresh review"));
        verify(leases).release(lease);
    }

    @Test
    void reviewPullRequestPinsEnrichmentAndDoesNotStoreCodeSnapshots() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("assistant", "previous review");
        String diff = "diff --git a/src/Foo.java b/src/Foo.java\n+int x = 1;";
        String code = "class Foo { int x = 1; int unchangedField = 2; }";
        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(repositoryClient.getReviewSnapshot("testowner", "testrepo", 1L))
                .thenReturn(new ReviewSnapshot(HEAD, BASE, BASE, diff, true));
        when(repositoryClient.getFileContent("testowner", "testrepo", "src/Foo.java", HEAD)).thenReturn(code);
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString()))
                .thenReturn("{\"summary\":\"Fresh review\",\"findings\":[]}");

        assertTrue(codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed());

        verify(repositoryClient).getFileContent("testowner", "testrepo", "src/Foo.java", HEAD);
        verify(repositoryClient).getRepositoryTree("testowner", "testrepo", HEAD);
        verify(repositoryClient, never()).getFileContent(anyString(), anyString(), anyString(), eq("feature-branch"));
        ArgumentCaptor<String> input = ArgumentCaptor.forClass(String.class);
        verify(aiClient).submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), input.capture());
        assertTrue(input.getValue().contains(code));
        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(sessionService).addMessage(eq(session), eq("user"), stored.capture());
        assertFalse(stored.getValue().contains(code));
        verify(sessionService, never()).toAiMessages(any());
    }

    @Test
    void handleBotCommand_addsReactionAndResponds() {
        WebhookPayload payload = createCommentPayload("@ai_bot explain this");
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("");
        when(aiClient.chat(anyList(), eq("@ai_bot explain this"), eq(TEST_PROMPT), isNull()))
                .thenReturn("Here's my explanation");

        codeReviewService.handleBotCommand(payload, null);

        verify(repositoryClient).addReaction("testowner", "testrepo", CommentId.NumericCommentId.of(42L), "eyes");
        verify(repositoryClient).postPullRequestComment(eq("testowner"), eq("testrepo"), eq(1L), contains("Here's my explanation"));
    }

    @Test
    void handleBotCommand_commentWriteFailurePropagates() {
        WebhookPayload payload = createCommentPayload("@ai_bot explain this");
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");
        IllegalStateException writeFailure = new IllegalStateException("comment write failed");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(repositoryClient.getPullRequestDiff(any(), any(), anyLong())).thenReturn("Some random diff");
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull()))
                .thenReturn("Generated response");
        doThrow(writeFailure).when(repositoryClient)
                .postPullRequestComment(eq("testowner"), eq("testrepo"), eq(1L), anyString());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> codeReviewService.handleBotCommand(payload, null));

        assertEquals(writeFailure, thrown);
        verify(sessionService, never()).compactContextWindow(session);
    }

    @Test
    void handleBotCommand_aiFailureRemovesAcknowledgementAndPostsFailureComment() {
        WebhookPayload payload = createCommentPayload("@ai_bot explain this");
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");
        IllegalStateException aiFailure = new IllegalStateException("AI endpoint unavailable");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(repositoryClient.getPullRequestDiff(any(), any(), anyLong())).thenReturn("");
        doThrow(aiFailure).when(aiClient).chat(anyList(), anyString(), eq(TEST_PROMPT), isNull());

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> codeReviewService.handleBotCommand(payload, null));

        assertEquals(aiFailure, thrown);
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(repositoryClient);
        order.verify(repositoryClient).removeReaction("testowner", "testrepo", 42L, "eyes");
        order.verify(repositoryClient).postPullRequestComment(eq("testowner"), eq("testrepo"), eq(1L),
                contains("couldn't complete the AI review"));
    }

    @Test
    void handleBotCommand_existingSessionIncludesLatestDiffButStoresOriginalComment() {
        String comment = "@ai_bot explain the updated implementation";
        String latestDiff = "diff --git a/Foo.java b/Foo.java\n+int current = 2;";
        WebhookPayload payload = createCommentPayload(comment);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn(latestDiff);
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull()))
                .thenReturn("Updated explanation");

        codeReviewService.handleBotCommand(payload, null);

        ArgumentCaptor<String> modelInput = ArgumentCaptor.forClass(String.class);
        verify(aiClient).chat(anyList(), modelInput.capture(), eq(TEST_PROMPT), isNull());
        assertTrue(modelInput.getValue().contains(comment));
        assertTrue(modelInput.getValue().contains("Current pull request diff:"));
        assertTrue(modelInput.getValue().contains(latestDiff));
        verify(sessionService).addMessage(session, "user", comment);
        verify(sessionService).addMessage(session, "assistant", "Updated explanation");
    }

    @Test
    void handleBotCommand_newSessionKeepsDiffInInitialContextOnly() {
        String comment = "@ai_bot explain this";
        String latestDiff = "diff --git a/Foo.java b/Foo.java\n+int current = 2;";
        WebhookPayload payload = createCommentPayload(comment);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn(latestDiff);
        when(aiClient.chat(anyList(), eq(comment), eq(TEST_PROMPT), isNull()))
                .thenReturn("Explanation");

        codeReviewService.handleBotCommand(payload, null);

        verify(sessionService).addMessage(eq(session), eq("user"), contains(latestDiff));
        verify(aiClient).chat(anyList(), eq(comment), eq(TEST_PROMPT), isNull());
        verify(sessionService).addMessage(session, "user", comment);
    }

    @Test
    void handleBotCommand_existingSessionTruncatesLatestDiff() {
        String comment = "@ai_bot inspect the latest change";
        String omittedTail = "OMITTED_TAIL";
        String oversizedDiff = "x".repeat(CodeReviewService.MAX_DIFF_CHARS_FOR_CONTEXT) + omittedTail;
        WebhookPayload payload = createCommentPayload(comment);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build()
        ));
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn(oversizedDiff);
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull()))
                .thenReturn("Result");

        codeReviewService.handleBotCommand(payload, null);

        ArgumentCaptor<String> modelInput = ArgumentCaptor.forClass(String.class);
        verify(aiClient).chat(anyList(), modelInput.capture(), eq(TEST_PROMPT), isNull());
        assertTrue(modelInput.getValue().contains("...(truncated)"));
        assertFalse(modelInput.getValue().contains(omittedTail));
    }

    @Test
    void handleBotCommand_existingSessionStopsWhenLatestDiffFetchFails() {
        WebhookPayload payload = createCommentPayload("@ai_bot inspect the latest change");
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenThrow(new IllegalStateException("diff fetch failed"));


        assertThrows(IllegalStateException.class, () ->codeReviewService.handleBotCommand(payload, null));

        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), isNull());
        verify(repositoryClient).removeReaction("testowner", "testrepo", 42L, "eyes");
        verify(repositoryClient).postPullRequestComment(eq("testowner"), eq("testrepo"), eq(1L),
                contains("couldn't complete the AI review"));
    }

    @Test
    void handleBotCommand_existingSessionStopsWhenLatestDiffIsNull() {
        WebhookPayload payload = createCommentPayload("@ai_bot inspect the latest change");
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn(null);

        codeReviewService.handleBotCommand(payload, null);

        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), isNull());
        verify(repositoryClient, never()).postPullRequestComment(
                anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void handlePrClosed_deletesSession() {
        WebhookPayload payload = createTestPayload();

        codeReviewService.handlePrClosed(payload);

        verify(sessionService).deleteSession("testowner", "testrepo", 1L);
    }

    @Test
    void formatReviewComment_containsHeader() {
        String result = codeReviewService.formatReviewComment("some review text");
        assertTrue(result.contains("🤖 AI Code Review"));
        assertTrue(result.contains("some review text"));
        assertTrue(result.contains("Automated review by AI Git Bot"));
    }

    @Test
    void formatBotResponse_containsHeader() {
        String result = codeReviewService.formatBotResponse("some response");
        assertTrue(result.contains("🤖 Bot Response"));
        assertTrue(result.contains("some response"));
        assertTrue(result.contains("Response by AI Git Bot"));
    }

    @Test
    void handleInlineComment_postsInlineReviewComment() {
        WebhookPayload payload = createInlineCommentPayload(
                "@ai_bot explain this", "src/main/java/Foo.java",
                "@@ -10,7 +10,7 @@\n code context", 15);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(aiClient.chat(anyList(), contains("src/main/java/Foo.java"), eq(TEST_PROMPT), isNull()))
                .thenReturn("Here's the explanation");

        codeReviewService.handleInlineComment(payload, null);

        verify(repositoryClient).addReaction("testowner", "testrepo", CommentId.NumericCommentId.of(55L), "eyes");
        verify(repositoryClient).postInlineReviewComment(
                eq("testowner"), eq("testrepo"), eq(1L),
                eq("src/main/java/Foo.java"), eq(15),
                contains("Here's the explanation"));
    }

    @Test
    void handleInlineComment_aiFailurePropagatesAndPostsNothing() {
        WebhookPayload payload = createInlineCommentPayload(
                "@ai_bot explain this", "src/main/java/Foo.java",
                "@@ -10,7 +10,7 @@\n code context", 15);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        IllegalStateException aiFailure = new IllegalStateException("HTTP 429");
        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull())).thenThrow(aiFailure);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> codeReviewService.handleInlineComment(payload, null));

        assertEquals(aiFailure, thrown);
        verify(repositoryClient, never()).postInlineReviewComment(
                anyString(), anyString(), anyLong(), anyString(), anyInt(), anyString());
        verify(repositoryClient, never()).postPullRequestComment(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void handleInlineComment_fallsBackToRegularComment_whenNoLine() {
        WebhookPayload payload = createInlineCommentPayload(
                "@ai_bot explain this", "src/main/java/Foo.java",
                "@@ -10,7 +10,7 @@\n code context", null);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull()))
                .thenReturn("Explanation without line");

        codeReviewService.handleInlineComment(payload, null);

        verify(repositoryClient, never()).postInlineReviewComment(anyString(), anyString(), anyLong(),
                anyString(), anyInt(), anyString());
        verify(repositoryClient).postPullRequestComment(eq("testowner"), eq("testrepo"), eq(1L),
                contains("Explanation without line"));
    }

    @Test
    void buildInlineCommentContext_includesFileAndDiffHunk() {
        String result = codeReviewService.buildInlineCommentContext(
                "src/Main.java", "@@ -1,5 +1,5 @@\n code", "@ai_bot explain this");
        assertTrue(result.contains("src/Main.java"));
        assertTrue(result.contains("@@ -1,5 +1,5 @@"));
        assertTrue(result.contains("@ai_bot explain this"));
    }

    @Test
    void buildInlineCommentContext_withoutDiffHunk() {
        String result = codeReviewService.buildInlineCommentContext(
                "src/Main.java", null, "@ai_bot what is this?");
        assertTrue(result.contains("src/Main.java"));
        assertFalse(result.contains("diff hunk"));
        assertTrue(result.contains("@ai_bot what is this?"));
    }

    @Test
    void resolvePrNumber_fromIssue() {
        WebhookPayload payload = createCommentPayload("test");
        Long result = codeReviewService.resolvePrNumber(payload);
        assertEquals(1L, result);
    }

    @Test
    void resolvePrNumber_fromPullRequest() {
        WebhookPayload payload = new WebhookPayload();
        WebhookPayload.PullRequest pr = new WebhookPayload.PullRequest();
        pr.setNumber(5L);
        payload.setPullRequest(pr);
        Long result = codeReviewService.resolvePrNumber(payload);
        assertEquals(5L, result);
    }

    @Test
    void handleReviewSubmitted_fetchesAndProcessesBotMentions() {
        WebhookPayload payload = createReviewSubmittedPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 2L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 2L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));

        // Set up review fetching
        GiteaReview review = new GiteaReview();
        review.setId(10L);
        review.setState("COMMENT");
        when(repositoryClient.getReviews("testowner", "testrepo", 2L))
                .thenReturn(List.of(review));

        // Set up review comments - one with bot mention, one without
        GiteaReviewComment botComment = new GiteaReviewComment();
        botComment.setId(CommentId.NumericCommentId.of(100L));
        botComment.setBody("@ai_bot explain this");
        botComment.setPath("src/main/java/Foo.java");
        botComment.setDiffHunk("@@ -10,7 +10,7 @@\n code");
        botComment.setLine(15);

        GiteaReviewComment normalComment = new GiteaReviewComment();
        normalComment.setId(CommentId.NumericCommentId.of(101L));
        normalComment.setBody("just a regular comment");
        normalComment.setPath("src/main/java/Bar.java");
        normalComment.setLine(5);

        when(repositoryClient.getReviewComments("testowner", "testrepo", 2L, 10L))
                .thenReturn(List.of(botComment, normalComment));

        when(aiClient.chat(anyList(), contains("src/main/java/Foo.java"), eq(TEST_PROMPT), isNull()))
                .thenReturn("Here's the explanation");

        codeReviewService.handleReviewSubmitted(payload, null);

        // Should only process the bot-mentioning comment
        verify(repositoryClient).addReaction("testowner", "testrepo", CommentId.NumericCommentId.of(100L), "eyes");
        verify(repositoryClient).postInlineReviewComment(
                eq("testowner"), eq("testrepo"), eq(2L),
                eq("src/main/java/Foo.java"), eq(15),
                contains("Here's the explanation"));

        // Should NOT react to the normal comment
        verify(repositoryClient, never()).addReaction("testowner", "testrepo", CommentId.NumericCommentId.of(101L), "eyes");
    }

    @Test
    void handleReviewSubmitted_oneFailedCommentDoesNotFailTheOthers() {
        stubReviewWithBotMentions(mentionOn("src/main/java/Foo.java", 100L), mentionOn("src/main/java/Bar.java", 101L));
        when(aiClient.chat(anyList(), contains("src/main/java/Foo.java"), eq(TEST_PROMPT), isNull()))
                .thenThrow(new IllegalStateException("HTTP 429"));
        when(aiClient.chat(anyList(), contains("src/main/java/Bar.java"), eq(TEST_PROMPT), isNull()))
                .thenReturn("Here's the explanation");

        assertDoesNotThrow(() -> codeReviewService.handleReviewSubmitted(createReviewSubmittedPayload(), null));

        verify(repositoryClient).postInlineReviewComment(eq("testowner"), eq("testrepo"), eq(2L),
                eq("src/main/java/Bar.java"), eq(15), contains("Here's the explanation"));
    }

    @Test
    void handleReviewSubmitted_failsWhenEveryCommentFailed() {
        stubReviewWithBotMentions(mentionOn("src/main/java/Foo.java", 100L), mentionOn("src/main/java/Bar.java", 101L));
        IllegalStateException aiFailure = new IllegalStateException("HTTP 429");
        when(aiClient.chat(anyList(), anyString(), eq(TEST_PROMPT), isNull())).thenThrow(aiFailure);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> codeReviewService.handleReviewSubmitted(createReviewSubmittedPayload(), null));

        assertEquals("All 2 review comment(s) failed", thrown.getMessage());
        assertEquals(aiFailure, thrown.getCause());
        verify(repositoryClient, never()).postInlineReviewComment(
                anyString(), anyString(), anyLong(), anyString(), anyInt(), anyString());
    }

    private void stubReviewWithBotMentions(GiteaReviewComment... comments) {
        ReviewSession session = new ReviewSession("testowner", "testrepo", 2L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");
        when(sessionService.getOrCreateSession("testowner", "testrepo", 2L, SESSION_PROMPT_KEY)).thenReturn(session);
        lenient().when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        GiteaReview review = new GiteaReview();
        review.setId(10L);
        when(repositoryClient.getReviews("testowner", "testrepo", 2L)).thenReturn(List.of(review));
        when(repositoryClient.getReviewComments("testowner", "testrepo", 2L, 10L)).thenReturn(List.of(comments));
    }

    private static GiteaReviewComment mentionOn(String path, long id) {
        GiteaReviewComment comment = new GiteaReviewComment();
        comment.setId(CommentId.NumericCommentId.of(id));
        comment.setBody("@ai_bot explain this");
        comment.setPath(path);
        comment.setDiffHunk("@@ -10,7 +10,7 @@\n code");
        comment.setLine(15);
        return comment;
    }

    @Test
    void handleReviewSubmitted_reviewsUnavailable_answersNothingAndDoesNotThrow() {
        when(repositoryClient.getReviews("testowner", "testrepo", 2L))
                .thenThrow(new IllegalStateException("Git provider unavailable"));

        assertDoesNotThrow(() -> codeReviewService.handleReviewSubmitted(createReviewSubmittedPayload(), null));

        verify(sessionService, never()).getOrCreateSession(any(), any(), any(), any());
        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), any());
    }

    @Test
    void handleReviewSubmitted_failureAfterMentionsWereFound_failsTheRun() {
        stubReviewWithBotMentions(mentionOn("src/main/java/Foo.java", 100L));
        when(sessionService.getOrCreateSession("testowner", "testrepo", 2L, SESSION_PROMPT_KEY))
                .thenThrow(new IllegalStateException("database unavailable"));

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> codeReviewService.handleReviewSubmitted(createReviewSubmittedPayload(), null));

        assertEquals("database unavailable", thrown.getMessage());
    }

    @Test
    void handleReviewSubmitted_noReviews_doesNothing() {
        WebhookPayload payload = createReviewSubmittedPayload();

        when(repositoryClient.getReviews("testowner", "testrepo", 2L))
                .thenReturn(List.of());

        codeReviewService.handleReviewSubmitted(payload, null);

        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void handleReviewSubmitted_noBotMentions_doesNothing() {
        WebhookPayload payload = createReviewSubmittedPayload();


        GiteaReview review = new GiteaReview();
        review.setId(10L);
        when(repositoryClient.getReviews("testowner", "testrepo", 2L))
                .thenReturn(List.of(review));

        GiteaReviewComment normalComment = new GiteaReviewComment();
        normalComment.setId(CommentId.NumericCommentId.of(101L));
        normalComment.setBody("just a regular comment");
        when(repositoryClient.getReviewComments("testowner", "testrepo", 2L, 10L))
                .thenReturn(List.of(normalComment));

        codeReviewService.handleReviewSubmitted(payload, null);

        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void handleReviewSubmitted_botOwnComments_filtered() {
        WebhookPayload payload = createReviewSubmittedPayload();
        // Everything an unfiltered comment would get answered with, so only the filter can
        // keep the AI from being asked; lenient because the filter returns before using it.
        ReviewSession session = new ReviewSession("testowner", "testrepo", 2L, null);
        lenient().when(sessionService.getOrCreateSession("testowner", "testrepo", 2L, SESSION_PROMPT_KEY))
                .thenReturn(session);
        lenient().when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        lenient().when(sessionService.toAiMessages(session)).thenReturn(List.of());
        lenient().when(aiClient.chat(anyList(), anyString(), anyString(), any())).thenReturn("answer");

        GiteaReview review = new GiteaReview();
        review.setId(10L);
        when(repositoryClient.getReviews("testowner", "testrepo", 2L))
                .thenReturn(List.of(review));

        // Bot's own comment that mentions itself (e.g. from its formatted response)
        GiteaReviewComment botOwnComment = new GiteaReviewComment();
        botOwnComment.setId(CommentId.NumericCommentId.of(200L));
        botOwnComment.setBody("## 🤖 Bot Response\n\nSome answer mentioning @ai_bot");
        botOwnComment.setPath("src/main/java/Foo.java");
        botOwnComment.setLine(10);
        // Recognised by the id of BOT_ACCOUNT, not by the login.
        GiteaReview.GiteaUser botUser = new GiteaReview.GiteaUser();
        botUser.setId(1L);
        botUser.setLogin("renamed_bot");
        botOwnComment.setUser(botUser);

        when(repositoryClient.getReviewComments("testowner", "testrepo", 2L, 10L))
                .thenReturn(List.of(botOwnComment));

        codeReviewService.handleReviewSubmitted(payload, null);

        // Bot's own comment should be filtered out — no AI call, no reaction
        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), anyString());
        verify(repositoryClient, never()).addReaction(anyString(), anyString(), any(CommentId.class), anyString());
    }

    @Test
    void handleReviewSubmitted_botAccountUnresolvable_answersNothingAndDoesNotThrow() {
        // Without the bot's account its own comments cannot be told apart, so none is answered.
        // Most submitted reviews are not meant for the bot, so this does not fail the run either.
        codeReviewService = new CodeReviewService(repositoryClient, aiClient,
                sessionService, owner -> {
                    throw new IllegalStateException("provider down");
                }, new ReviewConfigProperties(), SESSION_PROMPT_KEY, TEST_PROMPT,
                120000, 8, 60000, "");
        WebhookPayload payload = createReviewSubmittedPayload();
        GiteaReview review = new GiteaReview();
        review.setId(10L);
        when(repositoryClient.getReviews("testowner", "testrepo", 2L)).thenReturn(List.of(review));
        GiteaReviewComment humanComment = new GiteaReviewComment();
        humanComment.setId(CommentId.NumericCommentId.of(201L));
        humanComment.setBody("@ai_bot why is this needed?");
        when(repositoryClient.getReviewComments("testowner", "testrepo", 2L, 10L))
                .thenReturn(List.of(humanComment));

        assertDoesNotThrow(() -> codeReviewService.handleReviewSubmitted(payload, null));

        verify(sessionService, never()).getOrCreateSession(any(), any(), any(), any());
        verify(aiClient, never()).chat(anyList(), anyString(), anyString(), any());
    }

    private WebhookPayload createTestPayload() {
        WebhookPayload payload = new WebhookPayload();

        WebhookPayload.PullRequest pr = new WebhookPayload.PullRequest();
        pr.setNumber(1L);
        pr.setTitle("Test PR");
        pr.setBody("Test body");
        WebhookPayload.Head head = new WebhookPayload.Head();
        head.setRef("feature-branch");
        pr.setHead(head);
        payload.setPullRequest(pr);

        WebhookPayload.Owner owner = new WebhookPayload.Owner();
        owner.setLogin("testowner");

        WebhookPayload.Repository repository = new WebhookPayload.Repository();
        repository.setName("testrepo");
        repository.setFullName("testowner/testrepo");
        repository.setOwner(owner);
        payload.setRepository(repository);

        return payload;
    }

    private WebhookPayload createCommentPayload(String body) {
        WebhookPayload payload = new WebhookPayload();

        WebhookPayload.Comment comment = new WebhookPayload.Comment();
        comment.setId(CommentId.NumericCommentId.of(42L));
        comment.setBody(body);
        WebhookPayload.Owner commentUser = new WebhookPayload.Owner();
        commentUser.setLogin("testuser");
        comment.setUser(commentUser);
        payload.setComment(comment);

        WebhookPayload.Issue issue = new WebhookPayload.Issue();
        issue.setNumber(1L);
        issue.setTitle("Test PR");
        issue.setBody("Test body");
        issue.setPullRequest(new WebhookPayload.IssuePullRequest());
        payload.setIssue(issue);

        WebhookPayload.Owner owner = new WebhookPayload.Owner();
        owner.setLogin("testowner");

        WebhookPayload.Repository repository = new WebhookPayload.Repository();
        repository.setName("testrepo");
        repository.setFullName("testowner/testrepo");
        repository.setOwner(owner);
        payload.setRepository(repository);

        return payload;
    }

    private WebhookPayload createInlineCommentPayload(String body, String path, String diffHunk, Integer line) {
        WebhookPayload payload = createCommentPayload(body);
        payload.getComment().setId(CommentId.NumericCommentId.of(55L));
        payload.getComment().setPath(path);
        payload.getComment().setDiffHunk(diffHunk);
        payload.getComment().setLine(line);
        return payload;
    }

    private WebhookPayload createReviewSubmittedPayload() {
        WebhookPayload payload = new WebhookPayload();

        WebhookPayload.PullRequest pr = new WebhookPayload.PullRequest();
        pr.setNumber(2L);
        pr.setTitle("Test PR");
        pr.setBody("Test body");
        WebhookPayload.Head head = new WebhookPayload.Head();
        head.setRef("feature-branch");
        pr.setHead(head);
        payload.setPullRequest(pr);

        WebhookPayload.Review review = new WebhookPayload.Review();
        review.setType("pull_request_review_comment");
        review.setContent("");
        payload.setReview(review);

        WebhookPayload.Owner sender = new WebhookPayload.Owner();
        sender.setLogin("tom");
        payload.setSender(sender);

        WebhookPayload.Owner owner = new WebhookPayload.Owner();
        owner.setLogin("testowner");

        WebhookPayload.Repository repository = new WebhookPayload.Repository();
        repository.setName("testrepo");
        repository.setFullName("testowner/testrepo");
        repository.setOwner(owner);
        payload.setRepository(repository);

        return payload;
    }

    @Test
    void runReview_structuredOutputPublishesLocatedFindingsInline() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        String diff = "diff --git a/src/A.java b/src/A.java\n--- a/src/A.java\n+++ b/src/A.java\n"
                + "@@ -1,1 +1,2 @@\n one\n+return value();\n";
        ReviewSnapshot snapshot = new ReviewSnapshot(HEAD, BASE, BASE, diff, true);

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getReviewSnapshot("testowner", "testrepo", 1L)).thenReturn(snapshot);
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString())).thenReturn("""
                ```json
                {"summary": "One issue.", "findings": [
                  {"path": "src/A.java", "side": "new", "line": 2, "severity": "MEDIUM", "body": "Name this.", "quote": "return value();"}
                ]}
                ```
                """);
        when(repositoryClient.getFileContent("testowner", "testrepo", "src/A.java", HEAD))
                .thenReturn("one\nreturn value();\n");
        when(repositoryClient.publishInlineReview(any(), any(), any(), any(), anyString(), anyList(), any()))
                .thenAnswer(inv -> {
                    List<ReviewAnchorComment> anchors = inv.getArgument(5);
                    return new ReviewPublicationResult(ReviewPublicationResult.Status.PUBLISHED,
                            ReviewPublicationResult.Delivery.CONFIRMED,
                            anchors.stream().map(a -> new ReviewPublicationResult.CommentOutcome(a,
                                    ReviewPublicationResult.Delivery.CONFIRMED, "1")).toList(), null);
                });

        CodeReviewService.ReviewRun run = codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE);

        assertTrue(run.reviewed());
        assertTrue(run.actionAllowed());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReviewAnchorComment>> anchors = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(repositoryClient).publishInlineReview(eq("testowner"), eq("testrepo"), eq(1L), eq(snapshot),
                body.capture(), anchors.capture(), eq(PostReviewAction.NONE));
        assertEquals(1, anchors.getValue().size());
        assertEquals("src/A.java", anchors.getValue().getFirst().path());
        assertTrue(body.getValue().contains("One issue."));
        assertFalse(body.getValue().contains("Name this."), "inline detail must not be duplicated in the summary");
        verify(repositoryClient, never()).postReview(any(), any(), any(), any(), any());
        verify(sessionService).addMessage(eq(session), eq("assistant"), contains("src/A.java"));
    }

    @Test
    void runReview_pendingConflictDisallowsPostReviewAction() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        String diff = "diff --git a/src/A.java b/src/A.java\n--- a/src/A.java\n+++ b/src/A.java\n"
                + "@@ -1,1 +1,2 @@\n one\n+return value();\n";

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getReviewSnapshot("testowner", "testrepo", 1L))
                .thenReturn(new ReviewSnapshot(HEAD, BASE, BASE, diff, true));
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString())).thenReturn(
                "```json\n{\"summary\": \"s\", \"findings\": [{\"path\": \"src/A.java\", \"side\": \"new\", "
                        + "\"line\": 2, \"body\": \"x\", \"quote\": \"return value();\"}]}\n```");
        when(repositoryClient.getFileContent("testowner", "testrepo", "src/A.java", HEAD))
                .thenReturn("one\nreturn value();\n");
        when(repositoryClient.publishInlineReview(any(), any(), any(), any(), anyString(), anyList(), any()))
                .thenAnswer(inv -> ReviewPublicationResult.notWritten(
                        ReviewPublicationResult.Status.PENDING_CONFLICT, inv.getArgument(5), "pending"));

        CodeReviewService.ReviewRun run = codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE);

        assertTrue(run.reviewed());
        assertFalse(run.actionAllowed());
        verify(repositoryClient).postPullRequestCommentReturningId(eq("testowner"), eq("testrepo"), eq(1L), contains("x"));
    }

    @Test
    void runReview_cancellationPropagatesAndSkipsWrites() {
        WebhookPayload payload = createTestPayload();
        ReviewFence cancelled = location -> {
            throw new WorkflowCancelledException("superseded " + location);
        };

        assertThrows(WorkflowCancelledException.class,
                () -> codeReviewService.runReview(payload, null, 1L, false, null, cancelled));
        verify(aiClient, never()).submitReviewPrompt(anyString(), any(), anyString());
        verify(repositoryClient, never()).postReview(any(), any(), any(), any(), any());
        verify(sessionService, never()).addMessage(any(), anyString(), anyString());
    }

    @Test
    void reviewPullRequest_emptyReview_fallsBackToWarning() {
        WebhookPayload payload = createTestPayload();
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("diff --git a/file.txt b/file.txt\n+new line");
        when(aiClient.submitReviewPrompt(eq(REVIEW_PROMPT), isNull(), anyString()))
                .thenReturn("");

        codeReviewService.runReview(payload, null, 1L, false, null, ReviewFence.NONE).reviewed();

        verify(repositoryClient).postReviewReturningId(
                eq("testowner"), eq("testrepo"), eq(1L), contains(org.remus.giteabot.review.grounding.FindingGroundingService.PARSE_FAILURE), eq(PostReviewAction.NONE));
        verify(sessionService).addMessage(eq(session), eq("user"), contains("Test PR"));
        verify(sessionService).addMessage(eq(session), eq("assistant"), contains("review output could not be parsed"));
    }

    @Test
    void handleBotCommand_emptyResponse_fallsBackToWarning() {
        WebhookPayload payload = createCommentPayload("@ai_bot explain this");
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(repositoryClient.getPullRequestDiff("testowner", "testrepo", 1L))
                .thenReturn("");
        when(aiClient.chat(anyList(), eq("@ai_bot explain this"), eq(TEST_PROMPT), isNull()))
                .thenReturn("");

        codeReviewService.handleBotCommand(payload, null);

        verify(repositoryClient).addReaction("testowner", "testrepo", CommentId.NumericCommentId.of(42L), "eyes");
        verify(repositoryClient).postPullRequestComment(eq("testowner"), eq("testrepo"), eq(1L), contains("was empty or could not be generated"));
        verify(sessionService).addMessage(eq(session), eq("user"), eq("@ai_bot explain this"));
        verify(sessionService).addMessage(eq(session), eq("assistant"), contains("was empty or could not be generated"));
    }

    @Test
    void handleInlineComment_emptyResponse_fallsBackToWarning() {
        WebhookPayload payload = createInlineCommentPayload(
                "@ai_bot explain this", "src/main/java/Foo.java",
                "@@ -10,7 +10,7 @@\n code context", 15);
        ReviewSession session = new ReviewSession("testowner", "testrepo", 1L, null);
        session.addMessage("user", "Initial context");
        session.addMessage("assistant", "Initial review");

        when(sessionService.getOrCreateSession("testowner", "testrepo", 1L, SESSION_PROMPT_KEY)).thenReturn(session);
        when(sessionService.addMessage(any(), anyString(), anyString())).thenReturn(session);
        when(sessionService.toAiMessages(session)).thenReturn(List.of(
                AiMessage.builder().role("user").content("Initial context").build(),
                AiMessage.builder().role("assistant").content("Initial review").build()
        ));
        when(aiClient.chat(anyList(), contains("src/main/java/Foo.java"), eq(TEST_PROMPT), isNull()))
                .thenReturn("");

        codeReviewService.handleInlineComment(payload, null);

        verify(repositoryClient).addReaction("testowner", "testrepo", CommentId.NumericCommentId.of(55L), "eyes");
        verify(repositoryClient).postInlineReviewComment(
                eq("testowner"), eq("testrepo"), eq(1L),
                eq("src/main/java/Foo.java"), eq(15),
                contains("was empty or could not be generated"));
        verify(sessionService).addMessage(eq(session), eq("user"), contains("src/main/java/Foo.java"));
        verify(sessionService).addMessage(eq(session), eq("assistant"), contains("was empty or could not be generated"));
    }
}
