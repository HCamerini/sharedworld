package link.sharedworld;

import link.sharedworld.host.SharedWorldReleaseCoordinator;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the game open while a hosted world is still being saved to the cloud.
 *
 * <p>"Save and Quit to Title" runs the coordinated release (final upload,
 * backend finalization, automatic retries, error screen) before the player
 * reaches the menu. Closing the game outright (window close button, Alt+F4,
 * the title screen's Quit Game) used to skip all of that: the release started
 * from the shutdown event, then the process exited mid-upload and the world
 * only reached the cloud on the next launch, if at all.
 *
 * <p>Now a quit request while hosting is turned into the same graceful leave
 * the pause menu does, and the game closes by itself once the release has
 * finished. If the release parks on an error, the error screen stays up so the
 * player sees it and can retry. A quit request made again after
 * {@link #FORCE_QUIT_AFTER_MS} closes the game anyway; the persisted release
 * then resumes on the next launch, as before.
 *
 * <p>Called from MinecraftQuitGuardMixin (HEAD of {@code Minecraft.stop()})
 * and from the end-of-tick loader hook; render thread only.
 */
public final class SharedWorldQuitGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-quit-guard");
    static final long FORCE_QUIT_AFTER_MS = 10_000L;

    private static boolean holding;
    private static long holdStartedAtMs;
    private static boolean passThrough;

    private SharedWorldQuitGuard() {
    }

    /** Whether the game will close by itself once the current release finishes. */
    public static boolean isQuitPending() {
        return holding;
    }

    /**
     * Minecraft.stop() was called. Returns true to cancel this stop, keeping
     * the game running until the world is safely uploaded.
     */
    public static boolean onStopRequested(Minecraft minecraft) {
        if (passThrough) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (holding) {
            // The windowing layer keeps asking while its close flag is set;
            // clearing it again means only a NEW quit request reaches here.
            link.sharedworld.versioned.WindowCloseCompat.cancelWindowClose(minecraft);
            if (now - holdStartedAtMs < FORCE_QUIT_AFTER_MS) {
                return true;
            }
            LOGGER.warn("SharedWorld quit requested again while the world was still saving; closing anyway. The save resumes on the next launch.");
            holding = false;
            return false;
        }
        SharedWorldReleaseCoordinator releases = SharedWorldClient.releaseCoordinator();
        if (releases == null || SharedWorldClient.hostingManager() == null) {
            return false;
        }
        boolean releaseRunning = releases.isActive() || SharedWorldClient.hostingManager().isLeaveUploadRunning();
        // Also a managed world whose host attempt already dropped out of its
        // live state: leaving it still has to upload (the leave safety net).
        boolean hostingLive = (SharedWorldClient.hostingManager().activeHostSession() != null
                || SharedWorldClient.hostingManager().isManagedWorldServerOpen(minecraft))
                && minecraft.isLocalServer()
                && minecraft.level != null;
        if (!releaseRunning && !hostingLive) {
            return false;
        }
        holding = true;
        holdStartedAtMs = now;
        link.sharedworld.versioned.WindowCloseCompat.cancelWindowClose(minecraft);
        if (hostingLive && !releaseRunning) {
            LOGGER.info("SharedWorld quit requested while hosting; saving the world to the cloud first, the game closes when it is done.");
            // The same leave as the pause menu's "Save and Quit": the
            // disconnect mixin starts the graceful release and the saving
            // screen takes over.
            link.sharedworld.versioned.ClientCompat.disconnectFromWorld(minecraft);
        } else {
            LOGGER.info("SharedWorld quit requested while a world save is in progress; the game closes when it is done.");
        }
        return true;
    }

    /** End of every client tick: closes the game once the held release is over. */
    public static void tick(Minecraft minecraft) {
        if (!holding) {
            return;
        }
        SharedWorldReleaseCoordinator releases = SharedWorldClient.releaseCoordinator();
        boolean stillSaving = (releases != null && releases.isActive())
                || (SharedWorldClient.hostingManager() != null && SharedWorldClient.hostingManager().isLeaveUploadRunning());
        if (stillSaving || minecraft.level != null || minecraft.hasSingleplayerServer()) {
            // Includes a release parked on its error screen: the player must
            // see that the world was not saved, and can retry from there.
            return;
        }
        holding = false;
        passThrough = true;
        LOGGER.info("SharedWorld world save finished; closing the game as requested.");
        minecraft.stop();
    }
}
