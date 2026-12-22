package org.remus.giteabot.review.state;

import lombok.extern.slf4j.Slf4j;
import org.remus.giteabot.admin.BotRepository;
import org.remus.giteabot.admin.RepositoryPlatformFactory;
import org.remus.giteabot.admin.entity.Bot;
import org.remus.giteabot.repository.RepositoryApiClient;
import org.remus.giteabot.repository.model.PullRequestDetails;
import org.remus.giteabot.repository.model.PullRequestState;
import org.remus.giteabot.review.state.entity.ReviewRevisionRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

@Slf4j
@Component
public class ReviewStateGarbageCollector {

    private final ReviewRevisionRepository revisionRepository;
    private final ReviewFindingRepository findingRepository;
    private final BotRepository botRepository;
    private final RepositoryPlatformFactory clientFactory;
    private final Duration retention;
    private Supplier<Instant> nowSupplier = Instant::now;

    public ReviewStateGarbageCollector(ReviewRevisionRepository revisionRepository,
                                       ReviewFindingRepository findingRepository,
                                       BotRepository botRepository,
                                       RepositoryPlatformFactory clientFactory,
                                       @Value("${review-state.retention-after-close:P30D}") Duration retention) {
        this.revisionRepository = revisionRepository;
        this.findingRepository = findingRepository;
        this.botRepository = botRepository;
        this.clientFactory = clientFactory;
        this.retention = retention;
    }

    void setNowSupplierForTest(Supplier<Instant> nowSupplier) {
        this.nowSupplier = nowSupplier;
    }

    @Scheduled(cron = "${review-state.gc-cron:0 53 4 * * *}")
    public void runGarbageCollection() {
        int deleted = collectOnce();
        if (deleted > 0) {
            log.info("ReviewStateGarbageCollector: deleted {} review-state row(s), retention={}", deleted, retention);
        }
    }

    int collectOnce() {
        Instant cutoff = nowSupplier.get().minus(retention);
        Set<PullRequestKey> processed = new HashSet<>();
        int deleted = 0;
        for (ReviewRevisionRecord revision : revisionRepository.findByPrClosedAtBefore(cutoff)) {
            PullRequestKey key = new PullRequestKey(revision.getBotId(), revision.getRepoOwner(),
                    revision.getRepoName(), revision.getPrNumber());
            if (!processed.add(key)) {
                continue;
            }
            RepositoryApiClient client = providerClient(key);
            if (client == null) {
                continue;
            }
            Optional<PullRequestDetails> details;
            try {
                details = client.getPullRequestDetails(key.owner(), key.repo(), key.prNumber());
            } catch (RuntimeException e) {
                log.warn("Skipping review-state collection for {}/{}#{}: provider read failed: {}",
                        key.owner(), key.repo(), key.prNumber(), e.getMessage());
                continue;
            }
            PullRequestState state = details.map(PullRequestDetails::state).orElse(null);
            if (state == PullRequestState.OPEN) {
                revisionRepository.clearPrClosed(key.botId(), key.owner(), key.repo(), key.prNumber());
            } else if (state == PullRequestState.CLOSED_WITHOUT_MERGE || state == PullRequestState.MERGED) {
                deleted += findingRepository.deleteForPullRequest(key.botId(), key.owner(), key.repo(), key.prNumber());
                deleted += revisionRepository.deleteForPullRequest(key.botId(), key.owner(), key.repo(), key.prNumber());
            }
        }
        return deleted;
    }

    private RepositoryApiClient providerClient(PullRequestKey key) {
        try {
            Bot bot = botRepository.findByIdWithIntegrations(key.botId()).orElse(null);
            if (bot == null || bot.getGitIntegration() == null) {
                return null;
            }
            return clientFactory.getApiClient(bot.getGitIntegration());
        } catch (RuntimeException e) {
            log.warn("Skipping review-state collection for {}/{}#{}: provider client unavailable: {}",
                    key.owner(), key.repo(), key.prNumber(), e.getMessage());
            return null;
        }
    }

    private record PullRequestKey(Long botId, String owner, String repo, Long prNumber) {}
}
