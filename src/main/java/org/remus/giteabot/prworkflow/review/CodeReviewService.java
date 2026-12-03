package org.remus.giteabot.prworkflow.review;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.remus.giteabot.ai.AiClient;
import org.remus.giteabot.ai.model.AiMessage;
import org.remus.giteabot.config.ReviewConfigProperties;
import org.remus.giteabot.event.model.BotIdentity;
import org.remus.giteabot.event.model.WebhookPayload;
import org.remus.giteabot.notification.CommentAcknowledgement;
import org.remus.giteabot.prworkflow.review.enrichment.PrContextEnricher;
import org.remus.giteabot.repository.RepositoryApiClient;
import org.remus.giteabot.repository.model.CommentId;
import org.remus.giteabot.repository.model.RepositoryUser;
import org.remus.giteabot.repository.model.Review;
import org.remus.giteabot.repository.model.ReviewComment;
import org.remus.giteabot.repository.model.ReviewPublicationResult;
import org.remus.giteabot.repository.model.ReviewSnapshot;
import org.remus.giteabot.review.enrichment.PrContextEnricher;
import org.remus.giteabot.review.grounding.DoubleCheckSettings;
import org.remus.giteabot.review.grounding.DoubleCheckService.Budget;
import org.remus.giteabot.review.grounding.DoubleCheckService.Evidence;
import org.remus.giteabot.review.grounding.FindingGroundingService;
import org.remus.giteabot.review.grounding.GroundingResult;
import org.remus.giteabot.review.grounding.PinnedSourceReader;
import org.remus.giteabot.review.grounding.PriorFindingsDigest;
import org.remus.giteabot.review.grounding.PriorFindingsService;
import org.remus.giteabot.review.grounding.ThreadActionExecutor;
import org.remus.giteabot.review.state.ReviewRevisionRecord;
import org.remus.giteabot.review.state.ReviewRunLeaseService;
import org.remus.giteabot.review.state.ReviewRunLeaseService.LeaseToken;
import org.remus.giteabot.review.state.ReviewStateService;
import org.remus.giteabot.session.ReviewSession;
import org.remus.giteabot.session.SessionService;
import org.remus.giteabot.session.entity.ReviewSession;
import org.remus.giteabot.util.BotMention;
import org.remus.giteabot.util.GlobSet;
import org.remus.giteabot.util.Globs;
import org.springframework.web.client.HttpClientErrorException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Core code-review business logic.  Not a Spring-managed singleton — instances
 * are created per-bot by {@link org.remus.giteabot.admin.BotWebhookService}
 * with the bot's own {@link AiClient} and {@link RepositoryApiClient}.
 */
@Slf4j
public class CodeReviewService {

    static final int MAX_DIFF_CHARS_FOR_CONTEXT = 60000;

    private final RepositoryApiClient repositoryClient;
    private final AiClient aiClient;
    private final SessionService sessionService;
    /** The account the bot's Git integration authenticates as, by repository owner. */
    private final Function<String, RepositoryUser> botAccount;
    private final String sessionPromptKey;
    private final String reviewSystemPrompt;
    private final PrContextEnricher contextEnricher;
    private final int maxDiffCharsPerChunk;
    private final int maxDiffChunks;
    private final int retryTruncatedChunkChars;
    private final GlobSet excludedFiles;

    public CodeReviewService(RepositoryApiClient repositoryClient, AiClient aiClient,
                             SessionService sessionService, Function<String, RepositoryUser> botAccount,
                             ReviewConfigProperties reviewConfig,
                             String sessionPromptKey, String reviewSystemPrompt,
                             int maxDiffCharsPerChunk, int maxDiffChunks, int retryTruncatedChunkChars,
                             String excludedFilePatterns) {
        this(repositoryClient, aiClient, sessionService, botUsername, reviewConfig, sessionPromptKey,
                reviewSystemPrompt, maxDiffCharsPerChunk, maxDiffChunks, retryTruncatedChunkChars,
                excludedFilePatterns, DoubleCheckSettings.defaults());
    }

    public CodeReviewService(RepositoryApiClient repositoryClient, AiClient aiClient,
                             SessionService sessionService, String botUsername, ReviewConfigProperties reviewConfig,
                             String sessionPromptKey, String reviewSystemPrompt,
                             int maxDiffCharsPerChunk, int maxDiffChunks, int retryTruncatedChunkChars,
                             String excludedFilePatterns, DoubleCheckSettings doubleCheckSettings) {
        this(repositoryClient, aiClient, sessionService, botUsername, reviewConfig, sessionPromptKey,
                reviewSystemPrompt, maxDiffCharsPerChunk, maxDiffChunks, retryTruncatedChunkChars,
                excludedFilePatterns, doubleCheckSettings, null, null, null, null, null, null, null, null,
                Duration.ofMinutes(10));
    }

    public CodeReviewService(RepositoryApiClient repositoryClient, AiClient aiClient,
                             SessionService sessionService, String botUsername, ReviewConfigProperties reviewConfig,
                             String sessionPromptKey, String reviewSystemPrompt,
                             int maxDiffCharsPerChunk, int maxDiffChunks, int retryTruncatedChunkChars,
                             String excludedFilePatterns, DoubleCheckSettings doubleCheckSettings,
                             Long botId, ReviewRunLeaseService leases, ReviewStateService state,
                             PriorFindingsService priors, FindingGroundingService grounding,
                             ThreadActionExecutor threadActions, PrAuditEventService audit,
                             ReviewSkipService skip, Duration leaseTtl) {
        this.botId = botId;
        this.leases = leases;
        this.state = state;
        this.priors = priors;
        this.grounding = grounding;
        this.threadActions = threadActions;
        this.audit = audit;
        this.skip = skip;
        this.leaseTtl = leaseTtl;
        if (sessionPromptKey == null || sessionPromptKey.isBlank()) {
            throw new IllegalArgumentException("Session prompt key is required");
        }
        if (reviewSystemPrompt == null || reviewSystemPrompt.isBlank()) {
            throw new IllegalArgumentException("Review system prompt is required");
        }
        this.doubleCheckSettings = Objects.requireNonNull(doubleCheckSettings);
        this.repositoryClient = repositoryClient;
        this.aiClient = aiClient;
        this.sessionService = sessionService;
        this.botAccount = botAccount;
        this.sessionPromptKey = sessionPromptKey;
        this.reviewSystemPrompt = reviewSystemPrompt;
        this.contextEnricher = new PrContextEnricher(repositoryClient, reviewConfig);
        this.maxDiffCharsPerChunk = maxDiffCharsPerChunk;
        this.maxDiffChunks = maxDiffChunks;
        this.retryTruncatedChunkChars = retryTruncatedChunkChars;
        this.excludedFiles = GlobSet.ofValid(Globs.splitList(excludedFilePatterns),
                problem -> log.warn("Ignoring excluded file pattern. {}", problem));
    }

    public DoubleCheckSettings doubleCheckSettings() {
        return doubleCheckSettings;
    }

    /**
     * Fetches the PR diff and strips any file sections matching the configured
     * exclude patterns before it reaches chunking, enrichment, or the AI.
     */
    private String fetchFilteredDiff(String owner, String repo, Long prNumber) {
        String diff = repositoryClient.getPullRequestDiff(owner, repo, prNumber);
        return DiffFileFilter.filter(diff, excludedFiles);
    }

                                                                                                                                            /**
     * Reviews the pull request's diff and posts the review.
     *
     * @return {@code true} when a review was posted, {@code false} when there was no diff to review
     * @throws RuntimeException when the review failed, e.g. because every AI call failed
     */
    public boolean reviewPullRequest(WebhookPayload payload, String promptName) {
        String owner = payload.getRepository().getOwner().getLogin();
        String repo = payload.getRepository().getName();
        Long prNumber = payload.getPullRequest().getNumber();
        log.info("Starting fresh code review for PR #{} in {}/{}, run={}, prompt={}", prNumber, owner, repo, runId, promptName);
        PrAuditEvent event = PrAuditEvent.builder().botId(botId).repoOwner(owner).repoName(repo)
                .prNumber(prNumber).runId(runId).actorType("BOT").actorId(botUsername).build();
        fence.requireActive("before acquiring review lease");
        LeaseToken lease = leases.acquire(botId, owner, repo, prNumber);
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "standard-review-lease-" + runId);
            thread.setDaemon(true);
            return thread;
        });
        AtomicReference<RuntimeException> heartbeatFailure = new AtomicReference<>();
        ReviewFence held = location -> {
            fence.requireActive(location);
            if (heartbeatFailure.get() != null) throw heartbeatFailure.get();
            leases.assertHeld(lease);
        };
        ReviewSnapshot snapshot = null;
        try {
            long interval = Math.max(1, leaseTtl.toNanos() / 3);
            heartbeat.scheduleAtFixedRate(() -> {
                try { leases.renew(lease); }
                catch (RuntimeException e) { heartbeatFailure.compareAndSet(null, e); }
            }, interval, interval, TimeUnit.NANOSECONDS);
            held.requireActive("before reading current review snapshot");
            snapshot = ReviewPublicationService.snapshot(repositoryClient, owner, repo, prNumber);
            held.requireActive("before reconciling prior findings");
            PriorFindingsDigest digest = priors.load(repositoryClient, lease, "review", botUsername);
            if (skip.shouldSkip(repositoryClient, lease, "review", botUsername, snapshot, explicitRequest)) {
                held.requireActive("before posting unchanged revision reply");
                repositoryClient.postPullRequestComment(owner, repo, prNumber,
                        "No changes since last review at `"
                                + snapshot.headSha().substring(0, Math.min(7, snapshot.headSha().length())) + "`.");
                clearAcknowledgement(payload, held);
                return ReviewRun.SKIPPED;
            }
            String diff = DiffFileFilter.filter(snapshot.diff(), excludedFilePatterns);
            if (diff == null || diff.isBlank()) return ReviewRun.SKIPPED;
            snapshot = snapshot.withDiff(diff);
            Evidence evidence = snapshot.pinned()
                    ? new Evidence(new PinnedSourceReader(repositoryClient, owner, repo, snapshot.headSha()),
                            new PinnedSourceReader(repositoryClient, owner, repo, snapshot.effectiveBaseSha()), diff)
                    : new Evidence(null, null, diff);
            String additionalContext = evidence.pinned()
                    ? contextEnricher.buildEnrichedContext(owner, repo, prNumber, diff, snapshot.headSha(),
                            payload.getPullRequest().getBody(), evidence.head()) : "";
            String promptContext = additionalContext + "\n\n" + digest.promptBlock();
            GeneratedReview generated = reviewDiffWithChunking(payload.getPullRequest().getTitle(),
                    payload.getPullRequest().getBody(), diff, reviewSystemPrompt + ReviewOutputInstructions.standard(),
                    promptContext, held);
            ReviewDocument document = generated.document();
            GroundingResult grounded = grounding.ground(document, evidence, digest,
                    state.findingsForDedup(botId, owner, repo, prNumber, "review"), doubleCheckSettings, aiClient,
                    new Budget(maxDiffCharsPerChunk, maxDiffChunks), event, held);
            ReviewPublicationService.Outcome outcome = ReviewPublicationService.publish(repositoryClient,
                    snapshot, document.summary(), grounded, PostReviewAction.NONE, this::formatReviewComment,
                    held, state, leases, lease, "review", audit, event);
            if (!outcome.delivered()) return ReviewRun.SKIPPED;
            boolean threadFailures = !threadActions.execute(repositoryClient, lease, grounded.threadActions(),
                    botUsername, event, snapshot.headSha(), snapshot.effectiveBaseSha(), held).isEmpty();
            boolean degraded = grounded.degraded() || generated.incomplete() || threadFailures
                    || !digest.commentsComplete() || !outcome.approvalSafe();
            ReviewRevisionRecord revision = new ReviewRevisionRecord();
            revision.setBotId(botId);
            revision.setRepoOwner(owner);
            revision.setRepoName(repo);
            revision.setPrNumber(prNumber);
            revision.setWorkflowKey("review");
            revision.setHeadSha(snapshot.headSha());
            revision.setEffectiveBaseSha(snapshot.effectiveBaseSha());
            revision.setReviewedAt(Instant.now());
            revision.setDegraded(degraded);
            if (digest.commentCursor() != null) {
                revision.setLastSeenCommentAt(digest.commentCursor().timestamp());
                revision.setLastSeenCommentId(digest.commentCursor().id());
            }
            held.requireActive("before recording reviewed revision");
            state.upsertRevision(revision, lease);
            held.requireActive("before appending grounded review to chat session");
            ReviewSession session = sessionService.getOrCreateSession(owner, repo, prNumber, sessionPromptKey);

            String review;
            if (session.getMessages().isEmpty()) {
                // Initial review: use the chunked diff review with enriched context
                log.debug("LLM request [reviewDiff] for PR #{}: systemPrompt length={}, prTitle='{}', prBody length={}, diff length={}, additionalContext length={}",
                        prNumber, systemPrompt != null ? systemPrompt.length() : 0, prTitle,
                        prBody != null ? prBody.length() : 0, diff.length(),
                        additionalContext != null ? additionalContext.length() : 0);
                review = reviewDiffWithChunking(prTitle, prBody, diff, systemPrompt, additionalContext);
                log.debug("LLM response [reviewDiff] for PR #{}: length={}, preview='{}'",
                        prNumber, review.length(),
                        review.substring(0, Math.min(review.length(), 500)));

                if (review == null || review.isBlank()) {
                    review = "⚠️ *The review feedback was empty or could not be generated.*";
                }

                // Store a summary user message and the review in the session
                String userSummary = buildPrSummaryMessage(prTitle, prBody);
                sessionService.addMessage(session, "user", userSummary);
                sessionService.addMessage(session, "assistant", review);
            } else {
                // PR was updated: use conversation history with the current diff and enriched context
                String updateMessage = buildPrUpdateMessage(prTitle, diff);
                List<AiMessage> history = sessionService.toAiMessages(session);
                // Fresh enrichment is request-only context; keep file snapshots out of stored history.
                String modelInput = additionalContext.isBlank()
                        ? updateMessage
                        : updateMessage + "\n\n**Additional Context:**\n" + additionalContext;

                log.debug("LLM request [chat/update] for PR #{}: history size={}, modelInput length={}, systemPrompt length={}",
                        prNumber, history.size(), modelInput.length(),
                        systemPrompt != null ? systemPrompt.length() : 0);
                review = aiClient.chat(history, modelInput, systemPrompt, null);
                log.debug("LLM response [chat/update] for PR #{}: length={}, preview='{}'",
                        prNumber, review != null ? review.length() : 0,
                        review != null ? review.substring(0, Math.min(review.length(), 500)) : "null");

                if (review == null || review.isBlank()) {
                    review = "⚠️ *The review feedback was empty or could not be generated.*";
                }

                sessionService.addMessage(session, "user", updateMessage);
                sessionService.addMessage(session, "assistant", review);
            }



            String commentBody = formatReviewComment(review);
            repositoryClient.postReviewComment(owner, repo, prNumber, commentBody);

            // Compact context window to reduce memory/token usage for subsequent calls
            sessionService.compactContextWindow(session);
            boolean actionAllowed = outcome.inlineStatus() != ReviewPublicationResult.Status.PENDING_CONFLICT
                    && !(action == PostReviewAction.APPROVE && degraded);
            if (actionAllowed && action != null) {
                held.requireActive("before posting post-review action");
                repositoryClient.postReviewAction(owner, repo, prNumber, action);
            }
            log.info("Grounded review completed for PR #{} in {}/{} (inline {}: {}/{} confirmed)",
                    prNumber, owner, repo, outcome.inlineStatus(), outcome.inlineConfirmed(), outcome.inlineRequested());
            return new ReviewRun(true, actionAllowed);
        } catch (ReviewRunLeaseService.LeaseLostException e) {
            audit.recordGroundingWarning(event, "REVIEW", "lease lost",
                    snapshot == null ? null : snapshot.headSha(), snapshot == null ? null : snapshot.effectiveBaseSha());
            throw e;
        } finally {
            heartbeat.shutdownNow();
            try { leases.release(lease); }
            catch (RuntimeException e) { log.warn("Could not release PR review lease; relying on expiry: {}", e.getMessage()); }
        }
    }

            log.info("Code review completed for PR #{} in {}/{}", prNumber, owner, repo);
            return true;
        } catch (Exception e) {
            log.error("Code review failed for PR #{} in {}/{}: {}", prNumber, owner, repo, e.getMessage());
            throw e;
        }
    }

    public void handleBotCommand(WebhookPayload payload, String promptName) {
        String owner = payload.getRepository().getOwner().getLogin();
        String repo = payload.getRepository().getName();
        Long prNumber = payload.getIssue().getNumber();
        CommentId commentId = payload.getComment().getId();
        String commentBody = payload.getComment().getBody();

        log.info("Handling bot command in comment #{} for PR #{} in {}/{}", commentId, prNumber, owner, repo);

        boolean reactionAdded = false;
        try {
            CommentAcknowledgement.acknowledge(repositoryClient, owner, repo, commentId);

            String systemPrompt = reviewSystemPrompt;

            // Get or create session
            ReviewSession session = sessionService.getOrCreateSession(owner, repo, prNumber, sessionPromptKey);
            boolean newSession = session.getMessages().isEmpty();
            String diff = fetchFilteredDiff(owner, repo, prNumber);
            if (diff == null) {
                log.warn("Failed to fetch diff for PR #{} in {}/{}", prNumber, owner, repo);
                return;
            }

            // If session is empty, add context from the PR
            if (newSession) {
                var prContext = buildPrContextString(payload, diff, owner, repo, prNumber);
                sessionService.addMessage(session, "user", prContext);
                sessionService.addMessage(session, "assistant",
                        "I've reviewed the pull request context. How can I help you?");
            }

            // Send the comment as a new message in the conversation
            List<AiMessage> history = sessionService.toAiMessages(session);
            String messageForAi = newSession
                    ? commentBody
                    : buildBotCommandFollowUpMessage(commentBody, diff);
            log.debug("LLM request [chat/botCommand] for PR #{}: history size={}, commentBody length={}, systemPrompt length={}",
                    prNumber, history.size(), commentBody.length(),
                    systemPrompt != null ? systemPrompt.length() : 0);
            log.debug("LLM request [chat/botCommand] user message: '{}'",
                    commentBody.substring(0, Math.min(commentBody.length(), 500)));
            String response = aiClient.chat(history, messageForAi, systemPrompt, null);
            log.debug("LLM response [chat/botCommand] for PR #{}: length={}, preview='{}'",
                    prNumber, response != null ? response.length() : 0,
                    response != null ? response.substring(0, Math.min(response.length(), 500)) : "null");

            if (response == null || response.isBlank()) {
                response = "⚠️ *The response was empty or could not be generated.*";
            }

            // Store messages in session
            sessionService.addMessage(session, "user", commentBody);
            sessionService.addMessage(session, "assistant", response);

            // Post the response as a comment on the PR
            String formattedResponse = formatBotResponse(response);
            repositoryClient.postPullRequestComment(owner, repo, prNumber, formattedResponse);

            // Compact context window to reduce memory/token usage
            sessionService.compactContextWindow(session);

            log.info("Bot command handled for comment #{} on PR #{} in {}/{}", commentId, prNumber, owner, repo);
        } catch (Exception e) {
            if (reactionAdded) {
                try {
                    repositoryClient.removeReaction(owner, repo, commentId, "eyes");
                } catch (Exception cleanupException) {
                    log.warn("Failed to remove reaction from failed bot command comment #{}: {}",
                            commentId, cleanupException.getMessage());
                }
            }
            try {
                repositoryClient.postPullRequestComment(owner, repo, prNumber,
                        "⚠️ I couldn't complete the AI review because an error occurred while processing this request. "
                                + "Please try again later.");
            } catch (Exception commentException) {
                log.warn("Failed to post AI review failure comment on PR #{} in {}/{}: {}",
                        prNumber, owner, repo, commentException.getMessage());
            }
            log.error("Failed to handle bot command for comment #{} on PR #{} in {}/{}: {}",
                    commentId, prNumber, owner, repo, e.getMessage());
            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException(
                    "Failed to handle bot command for comment #" + commentId
                            + " on PR #" + prNumber,
                    e);
        }
    }

    private @NonNull String buildPrContextString(WebhookPayload payload, String diff,
                                                    String owner, String repo, Long prNumber) {
        String prContext = "This is a pull request. " +
                "Title: " + payload.getIssue().getTitle() + "\n" +
                "Description: " + (payload.getIssue().getBody() != null ? payload.getIssue().getBody() : "N/A");
        if (diff != null && !diff.isBlank()) {
            // Truncate diff to avoid excessively large context
            String truncatedDiff = diff.length() > MAX_DIFF_CHARS_FOR_CONTEXT
                    ? diff.substring(0, MAX_DIFF_CHARS_FOR_CONTEXT) + "\n...(truncated)" : diff;
            prContext += "\n\nDiff:\n```diff\n" + truncatedDiff + "\n```";
        }

        // Add enriched context
        String headRef = resolveHeadRef(payload);
        String prBody = payload.getIssue() != null ? payload.getIssue().getBody() : null;
        String enrichedContext = gatherAdditionalContext(owner, repo, prNumber, diff, headRef, prBody);
        if (!enrichedContext.isEmpty()) {
            prContext += "\n\n" + enrichedContext;
        }

        return prContext;
    }

    private String buildBotCommandFollowUpMessage(String commentBody, String diff) {
        if (diff == null || diff.isBlank()) {
            return commentBody;
        }
        String truncatedDiff = diff.length() > MAX_DIFF_CHARS_FOR_CONTEXT
                ? diff.substring(0, MAX_DIFF_CHARS_FOR_CONTEXT) + "\n...(truncated)"
                : diff;
        return commentBody + "\n\nCurrent pull request diff:\n```diff\n"
                + truncatedDiff + "\n```";
    }

    public void handleInlineComment(WebhookPayload payload, String promptName) {
        String owner = payload.getRepository().getOwner().getLogin();
        String repo = payload.getRepository().getName();
        Long prNumber = resolvePrNumber(payload);
        CommentId commentId = payload.getComment().getId();
        String commentBody = payload.getComment().getBody();
        String filePath = payload.getComment().getPath();
        String diffHunk = payload.getComment().getDiffHunk();
        Integer line = payload.getComment().getLine();

        log.info("Handling inline comment #{} on file {} for PR #{} in {}/{}",
                commentId, filePath, prNumber, owner, repo);

        try {
            CommentAcknowledgement.acknowledge(repositoryClient, owner, repo, commentId);

            String systemPrompt = reviewSystemPrompt;

            // Get or create session for conversation context
            ReviewSession session = sessionService.getOrCreateSession(owner, repo, prNumber, sessionPromptKey);

            // If session is empty, add PR context
            if (session.getMessages().isEmpty()) {
                String diff = fetchFilteredDiff(owner, repo, prNumber);
                String prTitle = payload.getIssue() != null ? payload.getIssue().getTitle() : "";
                String prBody = payload.getIssue() != null ? payload.getIssue().getBody() : null;
                String prContext = "This is a pull request in " + owner + "/" + repo + ".";
                if (prTitle != null && !prTitle.isBlank()) {
                    prContext += " Title: " + prTitle;
                }
                if (prBody != null && !prBody.isBlank()) {
                    prContext += "\nDescription: " + prBody;
                }
                if (diff != null && !diff.isBlank()) {
                    String truncatedDiff = diff.length() > MAX_DIFF_CHARS_FOR_CONTEXT
                            ? diff.substring(0, MAX_DIFF_CHARS_FOR_CONTEXT) + "\n...(truncated)" : diff;
                    prContext += "\n\nDiff:\n```diff\n" + truncatedDiff + "\n```";
                }

                // Add enriched context
                String headRef = resolveHeadRef(payload);
                String enrichedContext = gatherAdditionalContext(owner, repo, prNumber, diff, headRef, prBody);
                if (!enrichedContext.isEmpty()) {
                    prContext += "\n\n" + enrichedContext;
                }

                sessionService.addMessage(session, "user", prContext);
                sessionService.addMessage(session, "assistant",
                        "I've reviewed the pull request context. How can I help you?");
            }

            var formattedResponse = buildInlineCommentAndSend(filePath, diffHunk, commentBody, session, systemPrompt, null);
            if (line != null && line > 0) {
                try {
                    repositoryClient.postInlineReviewComment(owner, repo, prNumber,
                            filePath, line, formattedResponse);
                } catch (Exception e) {
                    log.warn("Failed to post inline reply, falling back to regular comment: {}", e.getMessage());
                    repositoryClient.postPullRequestComment(owner, repo, prNumber, formattedResponse);
                }
            } else {
                repositoryClient.postPullRequestComment(owner, repo, prNumber, formattedResponse);
            }

            // Compact context window to reduce memory/token usage
            sessionService.compactContextWindow(session);

            log.info("Inline comment handled for comment #{} on PR #{} in {}/{}",
                    commentId, prNumber, owner, repo);
        } catch (Exception e) {
            log.error("Failed to handle inline comment #{} on PR #{} in {}/{}: {}",
                    commentId, prNumber, owner, repo, e.getMessage());
            throw e;
        }
    }

    private String buildInlineCommentAndSend(String filePath, String diffHunk, String commentBody, ReviewSession session, String systemPrompt, String modelOverride) {
        // Build context message with file/code context
        String contextMessage = buildInlineCommentContext(filePath, diffHunk, commentBody);

        // Send to AI
        List<AiMessage> history = sessionService.toAiMessages(session);
        log.debug("LLM request [chat/inline] for file '{}': history size={}, contextMessage length={}, systemPrompt length={}",
                filePath, history.size(), contextMessage.length(),
                systemPrompt != null ? systemPrompt.length() : 0);
        log.debug("LLM request [chat/inline] user message: '{}'",
                contextMessage.substring(0, Math.min(contextMessage.length(), 500)));
        String response = aiClient.chat(history, contextMessage, systemPrompt, modelOverride);
        log.debug("LLM response [chat/inline] for file '{}': length={}, preview='{}'",
                filePath, response != null ? response.length() : 0,
                response != null ? response.substring(0, Math.min(response.length(), 500)) : "null");

        if (response == null || response.isBlank()) {
            response = "⚠️ *The response was empty or could not be generated.*";
        }

        // Store in session
        sessionService.addMessage(session, "user", contextMessage);
        sessionService.addMessage(session, "assistant", response);

        // Reply inline at the same file/line if possible
        return formatBotResponse(response);
    }

    /**
     * Handles a review submitted event (action: "reviewed").
     * Gitea sends this when a user submits a review with inline comments.
     * The individual comments are NOT in the webhook payload, so we fetch them
     * from the repository API, filter for bot mentions, and respond to each.
     */
    public void handleReviewSubmitted(WebhookPayload payload, String promptName) {
        String owner = payload.getRepository().getOwner().getLogin();
        String repo = payload.getRepository().getName();
        Long prNumber = payload.getPullRequest().getNumber();

        log.info("Handling review submitted event for PR #{} in {}/{}", prNumber, owner, repo);

        List<ReviewComment> botMentionComments = findBotMentionComments(owner, repo, prNumber);
        if (botMentionComments.isEmpty()) {
            return;
        }

        try {
            String systemPrompt = reviewSystemPrompt;

            // Get or create session
            ReviewSession session = sessionService.getOrCreateSession(owner, repo, prNumber, sessionPromptKey);

            // If session is empty, add PR context
            if (session.getMessages().isEmpty()) {
                String diff = fetchFilteredDiff(owner, repo, prNumber);
                String prTitle = payload.getPullRequest().getTitle();
                String prBody = payload.getPullRequest().getBody();
                String prContext = "This is a pull request in " + owner + "/" + repo + ".";
                if (prTitle != null && !prTitle.isBlank()) {
                    prContext += " Title: " + prTitle;
                }
                if (prBody != null && !prBody.isBlank()) {
                    prContext += "\nDescription: " + prBody;
                }
                if (diff != null && !diff.isBlank()) {
                    String truncatedDiff = diff.length() > MAX_DIFF_CHARS_FOR_CONTEXT
                            ? diff.substring(0, MAX_DIFF_CHARS_FOR_CONTEXT) + "\n...(truncated)" : diff;
                    prContext += "\n\nDiff:\n```diff\n" + truncatedDiff + "\n```";
                }

                // Add enriched context
                String headRef = resolveHeadRef(payload);
                String enrichedContext = gatherAdditionalContext(owner, repo, prNumber, diff, headRef, prBody);
                if (!enrichedContext.isEmpty()) {
                    prContext += "\n\n" + enrichedContext;
                }

                sessionService.addMessage(session, "user", prContext);
                sessionService.addMessage(session, "assistant",
                        "I've reviewed the pull request context. How can I help you?");
            }

            // Process each bot-mentioning comment; one that fails does not stop the others
            List<RuntimeException> failures = new ArrayList<>();
            for (ReviewComment reviewComment : botMentionComments) {
                try {
                    processReviewComment(owner, repo, prNumber, reviewComment,
                            session, systemPrompt, null);
                } catch (RuntimeException e) {
                    log.error("Failed to process review comment #{} on PR #{} in {}/{}: {}",
                            reviewComment.getId(), prNumber, owner, repo, e.getMessage(), e);
                    failures.add(e);
                }
            }
            if (failures.size() == botMentionComments.size()) {
                throw new IllegalStateException(
                        "All " + failures.size() + " review comment(s) failed", failures.getLast());
            }

            // Compact context window after processing all comments
            sessionService.compactContextWindow(session);

            log.info("Review submitted event handled for PR #{} in {}/{}", prNumber, owner, repo);
        } catch (Exception e) {
            log.error("Failed to handle review submitted event for PR #{} in {}/{}: {}",
                    prNumber, owner, repo, e.getMessage());
            throw e;
        }
    }

    /**
     * The comments of the PR's latest review that mention the bot, excluding the bot's own.
     * Best effort: every submitted review arrives here, most of them not meant for the bot, so a
     * Git provider failure before any mention is known is logged and treated as "no mentions"
     * instead of failing the workflow run.
     */
    private List<ReviewComment> findBotMentionComments(String owner, String repo, Long prNumber) {
        try {
            List<Review> reviews = repositoryClient.getReviews(owner, repo, prNumber);
            if (reviews.isEmpty()) {
                log.warn("No reviews found for PR #{} in {}/{}", prNumber, owner, repo);
                return List.of();
            }

            // Take the latest review (highest ID)
            Review latestReview = reviews.stream()
                    .reduce((a, b) -> (b.getId() != null && (a.getId() == null || b.getId() > a.getId())) ? b : a)
                    .orElse(null);

            if (latestReview.getId() == null) {
                log.warn("No valid review found for PR #{} in {}/{}", prNumber, owner, repo);
                return List.of();
            }

            log.info("Processing latest review #{} for PR #{} in {}/{}", latestReview.getId(), prNumber, owner, repo);

            // Fetch comments for this review
            List<ReviewComment> comments = repositoryClient.getReviewComments(
                    owner, repo, prNumber, latestReview.getId());

            // Filter for comments that mention the bot, excluding the bot's own comments
            BotIdentity bot = new BotIdentity(botAccount.apply(owner));
            List<ReviewComment> botMentionComments = comments.stream()
                    .filter(c -> BotMention.isMentioned(c.getBody(), bot.alias()))
                    .filter(c -> !bot.hasId(c.getUserId()))
                    .toList();

            if (botMentionComments.isEmpty()) {
                log.debug("No bot-mentioning comments in review #{} for PR #{}", latestReview.getId(), prNumber);
            } else {
                log.info("Found {} bot-mentioning comment(s) in review #{} for PR #{}",
                        botMentionComments.size(), latestReview.getId(), prNumber);
            }
            return botMentionComments;
        } catch (RuntimeException e) {
            log.warn("Could not look for bot mentions in the latest review of PR #{} in {}/{}: {}",
                    prNumber, owner, repo, e.getMessage());
            return List.of();
        }
    }

    private void processReviewComment(String owner, String repo, Long prNumber,
                                      ReviewComment reviewComment, ReviewSession session,
                                      String systemPrompt, String modelOverride) {
        CommentId commentId = reviewComment.getId();
        String filePath = reviewComment.getPath();
        String diffHunk = reviewComment.getDiffHunk();
        String commentBody = reviewComment.getBody();
        Integer line = reviewComment.getLine();

        log.info("Processing review comment #{} on file {} for PR #{}", commentId, filePath, prNumber);

        CommentAcknowledgement.acknowledge(repositoryClient, owner, repo, commentId);

        // Build context message
        var formattedResponse = buildInlineCommentAndSend(filePath, diffHunk, commentBody, session, systemPrompt, modelOverride);
        if (line != null && line > 0) {
            try {
                repositoryClient.postInlineReviewComment(owner, repo, prNumber,
                        filePath, line, formattedResponse);
            } catch (Exception e) {
                log.warn("Failed to post inline reply for review comment #{}, falling back to regular comment: {}",
                        commentId, e.getMessage());
                repositoryClient.postPullRequestComment(owner, repo, prNumber, formattedResponse);
            }
        } else {
            repositoryClient.postPullRequestComment(owner, repo, prNumber, formattedResponse);
        }
    }

    public void handlePrClosed(WebhookPayload payload) {
        String owner = payload.getRepository().getOwner().getLogin();
        String repo = payload.getRepository().getName();
        Long prNumber = payload.getPullRequest().getNumber();

        log.info("PR #{} in {}/{} was closed, deleting session", prNumber, owner, repo);
        sessionService.deleteSession(owner, repo, prNumber);
    }

    String formatReviewComment(String review) {
        return "## 🤖 AI Code Review\n\n" + review +
                "\n\n---\n*Automated review by AI Git Bot*";
    }

    String formatBotResponse(String response) {
        return "## 🤖 Bot Response\n\n" + response +
                "\n\n---\n*Response by AI Git Bot*";
    }

    private String buildPrSummaryMessage(String prTitle, String prBody) {
        StringBuilder sb = new StringBuilder();
        sb.append("I opened a pull request titled '").append(prTitle).append("'.");
        if (prBody != null && !prBody.isBlank()) {
            sb.append(" Description: ").append(prBody);
        }
        sb.append(" Please review it.");
        return sb.toString();
    }

    String buildInlineCommentContext(String filePath, String diffHunk, String commentBody) {
        StringBuilder sb = new StringBuilder();
        sb.append("Someone left an inline review comment on file `").append(filePath).append("`.\n\n");
        if (diffHunk != null && !diffHunk.isBlank()) {
            sb.append("Code context (diff hunk):\n```diff\n").append(diffHunk).append("\n```\n\n");
        }
        sb.append("Their comment/question:\n").append(commentBody);
        return sb.toString();
    }

    Long resolvePrNumber(WebhookPayload payload) {
        if (payload.getIssue() != null && payload.getIssue().getNumber() != null) {
            return payload.getIssue().getNumber();
        }
        if (payload.getPullRequest() != null && payload.getPullRequest().getNumber() != null) {
            return payload.getPullRequest().getNumber();
        }
        return null;
    }

    /**
     * Resolves the head branch ref from the webhook payload.
     * Tries PullRequest.head.ref first, then falls back to the default branch.
     */
    String resolveHeadRef(WebhookPayload payload) {
        if (payload.getPullRequest() != null && payload.getPullRequest().getHead() != null
                && payload.getPullRequest().getHead().getRef() != null) {
            return payload.getPullRequest().getHead().getRef();
        }
        // Fallback: try to get the default branch
        try {
            String owner = payload.getRepository().getOwner().getLogin();
            String repo = payload.getRepository().getName();
            return repositoryClient.getDefaultBranch(owner, repo);
        } catch (Exception e) {
            log.debug("Could not resolve head ref, falling back to 'main': {}", e.getMessage());
            return "main";
        }
    }

    /**
     * Gathers additional context for a PR review using the PrContextEnricher.
     * Returns an empty string if context gathering fails.
     */
    String gatherAdditionalContext(String owner, String repo, Long prNumber,
                                           String diff, String headRef, String prBody) {
        try {
            return contextEnricher.buildEnrichedContext(owner, repo, prNumber, diff, headRef, prBody);
        } catch (Exception e) {
            log.warn("Failed to gather additional context for PR #{} in {}/{}: {}",
                    prNumber, owner, repo, e.getMessage());
            return "";
        }
    }

    // ── Diff chunking (moved from AbstractAiClient) ──

    /**
     * Reviews a diff by splitting it into chunks, sending each to the AI provider,
     * and merging the structured results.
     */
    private GeneratedReview reviewDiffWithChunking(String prTitle, String prBody, String diff,
                                                  String systemPrompt, String additionalContext, ReviewFence fence) {
        log.info("Requesting code review from AI provider model={} (via chunking)", aiClient.getModel());
        ChunkingResult chunkingResult = splitDiffIntoChunks(diff);
        List<ReviewDocument> reviews = new ArrayList<>();
        int failedChunks = 0;
        Exception lastException = null;

        for (int i = 0; i < chunkingResult.chunks().size(); i++) {
            String chunk = chunkingResult.chunks().get(i);
            int chunkNumber = i + 1;
            int totalChunks = chunkingResult.chunks().size();

            fence.requireActive("before reviewing diff chunk " + chunkNumber + "/" + totalChunks);
            try {
                String review = reviewSingleChunk(prTitle, prBody, chunk, chunkNumber, totalChunks, false,
                        systemPrompt, additionalContext, fence);
                reviews.add(ReviewOutputParser.parse(review).document());
            } catch (WorkflowCancelledException | ReviewRunLeaseService.LeaseLostException e) {
                throw e;
            } catch (Exception e) {
                failedChunks++;
                lastException = e;
                log.warn("Review failed for chunk {}/{}: {}", chunkNumber, totalChunks, e.getMessage());
                if (totalChunks > 1) {
                    reviews.add(new ReviewDocument("_Review for diff chunk " + chunkNumber + "/" + totalChunks
                            + " failed._", List.of(), true));
                }
            }
        }

        if (failedChunks > 0 && failedChunks == chunkingResult.chunks().size()) {
            throw new RuntimeException("All " + failedChunks + " chunk(s) failed during review", lastException);
        }

        if (failedChunks > 0) {
            reviews.add(new ReviewDocument("**Note:** " + failedChunks + " of " + chunkingResult.chunks().size()
                    + " diff chunk(s) could not be reviewed due to API errors.", List.of(), true));
        }

        if (chunkingResult.wasTruncated()) {
            reviews.add(new ReviewDocument("**Warning:** review is incomplete because the diff was truncated after "
                    + maxDiffChunks + " chunks.", List.of(), true));
        }

        return new GeneratedReview(ReviewOutputParser.merge(reviews), failedChunks > 0 || chunkingResult.wasTruncated());
    }

    private record GeneratedReview(ReviewDocument document, boolean incomplete) {}

    private String reviewSingleChunk(String prTitle, String prBody, String diffChunk, int chunkNumber, int totalChunks,
                                     boolean isRetry, String systemPrompt, String additionalContext, ReviewFence fence) {
        fence.requireActive("before submitting review prompt");
        try {
            return reviewSingleChunkInternal(prTitle, prBody, diffChunk, chunkNumber, totalChunks, isRetry,
                    systemPrompt, additionalContext);
        } catch (HttpClientErrorException.BadRequest e) {
            if (aiClient.isPromptTooLongError(e) && !isRetry && diffChunk.length() > retryTruncatedChunkChars) {
                log.warn("Prompt too long for chunk {}/{} (chars={}), retrying with truncated chunk (chars={})",
                        chunkNumber,
                        totalChunks,
                        diffChunk.length(),
                        retryTruncatedChunkChars);
                String truncatedChunk = truncateDiff(diffChunk, retryTruncatedChunkChars);
                return reviewSingleChunk(prTitle, prBody, truncatedChunk, chunkNumber, totalChunks, true,
                        systemPrompt, additionalContext, fence);
            }
            throw e;
        }
    }

    private String reviewSingleChunkInternal(String prTitle, String prBody, String diffChunk,
                                             int chunkNumber, int totalChunks, boolean isRetry,
                                             String systemPrompt, String additionalContext) {
        String userMessage = buildUserMessage(prTitle, prBody, diffChunk, chunkNumber, totalChunks,
                isRetry, additionalContext);
        return aiClient.submitReviewPrompt(systemPrompt, null, userMessage);
    }

    ChunkingResult splitDiffIntoChunks(String diff) {
        if (diff == null || diff.isBlank()) {
            return new ChunkingResult(List.of(""), false);
        }

        List<String> chunks = new ArrayList<>();
        boolean truncated = false;
        String remaining = diff;

        while (!remaining.isEmpty() && chunks.size() < maxDiffChunks) {
            if (remaining.length() <= maxDiffCharsPerChunk) {
                chunks.add(remaining);
                remaining = "";
                break;
            }

            int splitIndex = findSplitIndex(remaining, maxDiffCharsPerChunk);
            chunks.add(remaining.substring(0, splitIndex));
            remaining = remaining.substring(splitIndex);
        }

        if (!remaining.isEmpty()) {
            truncated = true;
        }

        return new ChunkingResult(chunks, truncated);
    }

    int findSplitIndex(String text, int maxChars) {
        int candidate = text.lastIndexOf('\n', maxChars);
        if (candidate > 0) {
            return candidate;
        }
        return maxChars;
    }

    String buildUserMessage(String prTitle, String prBody, String diff, int chunkNumber, int totalChunks,
                            boolean isRetry, String additionalContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("Please review the following pull request.\n\n");
        sb.append("**Title:** ").append(prTitle).append("\n");
        if (prBody != null && !prBody.isBlank()) {
            sb.append("**Description:** ").append(prBody).append("\n");
        }
        if (totalChunks > 1) {
            sb.append("**Diff chunk:** ").append(chunkNumber).append("/").append(totalChunks).append("\n");
        }
        if (isRetry) {
            sb.append("**Note:** The diff for this chunk was truncated to fit model limits.\n");
        }
        if (additionalContext != null && !additionalContext.isBlank()) {
            sb.append("\n**Additional Context:**\n").append(additionalContext).append("\n");
        }
        sb.append("\n**Diff:**\n```diff\n").append(diff).append("\n```");
        return sb.toString();
    }

    String truncateDiff(String diffChunk, int maxChars) {
        if (diffChunk.length() <= maxChars) {
            return diffChunk;
        }
        return diffChunk.substring(0, maxChars) + "\n\n# ... truncated due to model input limit ...";
    }

    record ChunkingResult(List<String> chunks, boolean wasTruncated) {}
}
