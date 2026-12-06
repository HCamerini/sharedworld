package link.sharedworld.versioned;

import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;

/**
 * Clears a pending window-close request so the game keeps running (see
 * SharedWorldQuitGuard). 26.3 replaced GLFW with SDL and keeps the close
 * request in Window's private {@code shouldClose} field, set from the SDL
 * quit event and read every tick; Minecraft is unobfuscated from 26.1 on, so
 * the field name is stable on every loader. If the field cannot be reached the
 * guard still works, it just falls back to closing after its force-quit delay.
 */
public final class WindowCloseCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-quit-guard");
    private static final Field SHOULD_CLOSE = findShouldCloseField();

    private WindowCloseCompat() {
    }

    public static void cancelWindowClose(Minecraft minecraft) {
        if (SHOULD_CLOSE == null) {
            return;
        }
        try {
            SHOULD_CLOSE.setBoolean(minecraft.getWindow(), false);
        } catch (IllegalAccessException | RuntimeException exception) {
            LOGGER.warn("SharedWorld could not clear the window close request", exception);
        }
    }

    private static Field findShouldCloseField() {
        try {
            Field field = Window.class.getDeclaredField("shouldClose");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException exception) {
            LOGGER.warn("SharedWorld could not find Window.shouldClose; closing the game while hosting falls back to the force-quit delay", exception);
            return null;
        }
    }
}
