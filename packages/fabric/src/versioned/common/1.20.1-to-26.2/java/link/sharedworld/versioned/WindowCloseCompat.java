package link.sharedworld.versioned;

import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;

/**
 * Clears a pending window-close request so the game keeps running (see
 * SharedWorldQuitGuard). Up to 26.2 the close flag lives in GLFW; the handle
 * comes from the current GL context (render thread) so this compiles
 * unchanged against every mapped version. 26.3 (SDL) has its own copy.
 */
public final class WindowCloseCompat {
    private WindowCloseCompat() {
    }

    public static void cancelWindowClose(Minecraft minecraft) {
        long window = GLFW.glfwGetCurrentContext();
        if (window != 0L) {
            GLFW.glfwSetWindowShouldClose(window, false);
        }
    }
}
