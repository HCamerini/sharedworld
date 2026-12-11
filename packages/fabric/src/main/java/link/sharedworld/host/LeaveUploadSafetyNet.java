package link.sharedworld.host;

import link.sharedworld.api.SharedWorldApiClient;
import link.sharedworld.api.SharedWorldModels.EnterSessionResponseDto;
import link.sharedworld.api.SharedWorldModels.HostAssignmentDto;
import link.sharedworld.sync.ManagedWorldStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Last line of defence for "I left my hosted world and it never reached the cloud".
 *
 * <p>Normally leaving a hosted world runs the coordinated release (final
 * upload plus backend finalization). Some leaves never start it: the host
 * attempt had already dropped out of its live state (a silent startup or
 * confirmation failure, a lost lease) or the world was left through a path the
 * disconnect hook does not see. The working copy then keeps its
 * local-changes marker and the progress only reached the cloud the next time
 * the player hosted.
 *
 * <p>When a managed working copy's integrated server goes away with no release
 * running and the marker still present, this uploads it in the background:
 * take the host lease, publish the working copy as the newest backup, clear
 * the marker, hand the lease back. Up to {@link #MAX_ATTEMPTS} tries; if all
 * fail the player is told, and the next host start still publishes the
 * changes first exactly as before.
 */
final class LeaveUploadSafetyNet {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-leave-upload");
    static final int MAX_ATTEMPTS = 3;
    private static final long[] RETRY_DELAYS_MS = {5_000L, 15_000L};
    private static final long AWAIT_TIMEOUT_MS = 10 * 60_000L;

    private final SharedWorldApiClient apiClient;
    private final ManagedWorldStore worldStore;
    private final SharedWorldHostingManager.SyncAccess syncAccess;
    private final Executor backgroundExecutor;

    private volatile CompletableFuture<Void> running;

    LeaveUploadSafetyNet(
            SharedWorldApiClient apiClient,
            ManagedWorldStore worldStore,
            SharedWorldHostingManager.SyncAccess syncAccess,
            Executor backgroundExecutor
    ) {
        this.apiClient = apiClient;
        this.worldStore = Objects.requireNonNull(worldStore, "worldStore");
        this.syncAccess = Objects.requireNonNull(syncAccess, "syncAccess");
        this.backgroundExecutor = Objects.requireNonNull(backgroundExecutor, "backgroundExecutor");
    }

    boolean isRunning() {
        CompletableFuture<Void> current = this.running;
        return current != null && !current.isDone();
    }

    /**
     * Blocks (off the render thread) until a running upload has finished.
     * Returns false if it is still running after the wait: the caller must not
     * touch the working copy then (a new host start would race the upload).
     */
    boolean awaitIdle() throws InterruptedException {
        CompletableFuture<Void> current = this.running;
        if (current == null || current.isDone()) {
            return true;
        }
        LOGGER.info("SharedWorld waiting for the background upload of the previous session before entering a world");
        try {
            current.get(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException stillRunning) {
            return false;
        } catch (java.util.concurrent.ExecutionException ignored) {
            // The outcome was already logged and surfaced by the job itself.
        }
        return true;
    }

    /**
     * Starts the background upload for {@code worldId}. {@code onFailure}
     * receives a human-readable reason after the last attempt failed; it runs
     * on the background thread.
     */
    void start(String worldId, String worldName, Consumer<String> onFailure) {
        if (isRunning()) {
            return;
        }
        this.running = CompletableFuture.runAsync(() -> run(worldId, worldName, onFailure), this.backgroundExecutor);
    }

    private void run(String worldId, String worldName, Consumer<String> onFailure) {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                Outcome outcome = uploadOnce(worldId);
                switch (outcome) {
                    case UPLOADED -> LOGGER.info("SharedWorld uploaded the unreleased session of {} in the background (attempt {})", worldId, attempt);
                    case NOTHING_TO_UPLOAD -> LOGGER.info("SharedWorld found nothing left to upload for {}", worldId);
                    case SOMEONE_ELSE_HOSTING -> LOGGER.warn("SharedWorld could not upload the unreleased session of {}: another player is hosting it now; the changes are offered the next time you host", worldId);
                    case CONFLICT -> LOGGER.warn("SharedWorld did not upload the unreleased session of {}: the shared copy moved on since; you will be asked which copy to keep the next time you host", worldId);
                }
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception exception) {
                last = exception;
                LOGGER.warn("SharedWorld background upload of {} failed (attempt {}/{})", worldId, attempt, MAX_ATTEMPTS, exception);
                if (attempt < MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(RETRY_DELAYS_MS[Math.min(attempt - 1, RETRY_DELAYS_MS.length - 1)]);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
        String reason = last == null || last.getMessage() == null ? String.valueOf(last) : last.getMessage();
        LOGGER.error("SharedWorld gave up uploading {} ({}) after {} attempts; it will be published the next time you host", worldName, worldId, MAX_ATTEMPTS);
        onFailure.accept(reason);
    }

    private Outcome uploadOnce(String worldId) throws Exception {
        if (this.worldStore.localChanges(worldId) == null) {
            return Outcome.NOTHING_TO_UPLOAD;
        }
        Path workingCopy = this.worldStore.workingCopy(worldId);
        if (!Files.exists(workingCopy)) {
            return Outcome.NOTHING_TO_UPLOAD;
        }
        // Acknowledging the unclean-shutdown warning is right here: the
        // unclean shutdown it warns about is this player's own session, and
        // its progress is exactly what is about to be uploaded.
        EnterSessionResponseDto entered = this.apiClient.enterSession(worldId, null, true);
        HostAssignmentDto assignment = entered == null ? null : entered.assignment();
        if (!"host".equals(entered == null ? null : entered.action()) || assignment == null) {
            if (entered != null && entered.waiterSessionId() != null && !entered.waiterSessionId().isBlank()) {
                try {
                    this.apiClient.cancelWaiting(worldId, entered.waiterSessionId());
                } catch (Exception exception) {
                    LOGGER.debug("SharedWorld could not leave the waiting queue for {}", worldId, exception);
                }
            }
            return Outcome.SOMEONE_ELSE_HOSTING;
        }
        long epoch = assignment.runtimeEpoch();
        String token = assignment.hostToken();
        String hostPlayerUuid = this.apiClient.canonicalAssignedPlayerUuidWithHyphens(assignment.playerUuid());
        boolean graceful = false;
        try {
            if (entered.world() == null) {
                // Cannot tell whether the shared copy moved on: leave the
                // decision to the host-start prompt.
                graceful = true;
                return Outcome.CONFLICT;
            }
            String remoteSnapshotId = entered.world().lastSnapshotId();
            String localSnapshotId = this.worldStore.baselineSnapshotId(worldId);
            if (remoteSnapshotId != null && !remoteSnapshotId.equals(localSnapshotId)) {
                graceful = true;
                if (this.syncAccess.hasLocalChangesSinceBaseline(worldId, workingCopy, hostPlayerUuid)) {
                    // Someone else published since this copy last synced:
                    // choosing a side needs the player (the host-start prompt).
                    return Outcome.CONFLICT;
                }
                // Nothing here differs from what this copy last synced, and
                // the shared copy is newer: uploading would publish the OLD
                // copy over other players' progress. The marker is stale.
                this.worldStore.clearLocalChanges(worldId);
                return Outcome.NOTHING_TO_UPLOAD;
            }
            this.syncAccess.uploadSnapshot(worldId, workingCopy, hostPlayerUuid, epoch, token, progress -> {
            });
            this.worldStore.clearLocalChanges(worldId);
            graceful = true;
            return Outcome.UPLOADED;
        } finally {
            try {
                // Graceful only once the progress is safe: a failed upload
                // leaves the next entrant the same "progress may be missing"
                // warning a dropped host does.
                this.apiClient.releaseHost(worldId, graceful, epoch, token);
            } catch (Exception exception) {
                LOGGER.warn("SharedWorld could not hand back the host lease for {} after the background upload", worldId, exception);
            }
        }
    }

    enum Outcome {
        UPLOADED,
        NOTHING_TO_UPLOAD,
        SOMEONE_ELSE_HOSTING,
        CONFLICT
    }
}
