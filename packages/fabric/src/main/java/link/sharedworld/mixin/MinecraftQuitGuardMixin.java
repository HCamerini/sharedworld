package link.sharedworld.mixin;

import link.sharedworld.SharedWorldQuitGuard;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Every way of closing the game (window close button, Alt+F4, Quit Game)
 * goes through Minecraft.stop(); while a hosted world still has to reach the
 * cloud, SharedWorldQuitGuard cancels it and closes the game itself once the
 * world is saved.
 */
@Mixin(Minecraft.class)
abstract class MinecraftQuitGuardMixin {
    @Inject(method = "stop", at = @At("HEAD"), cancellable = true)
    private void sharedworld$holdQuitUntilWorldSaved(CallbackInfo callbackInfo) {
        if (SharedWorldQuitGuard.onStopRequested((Minecraft) (Object) this)) {
            callbackInfo.cancel();
        }
    }
}
