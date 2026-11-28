package net.vulkanmod.mixin.chunk;

import net.minecraft.client.renderer.SectionBufferBuilderPool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * VulkanMod builds chunk meshes with its own per-thread buffers, so the vanilla section buffer
 * pool is never used. Vanilla still allocates one pack (about 9 MB of native memory) per CPU
 * thread; requesting zero threads makes it allocate the minimum of one pack instead.
 */
@Mixin(SectionBufferBuilderPool.class)
public class SectionBufferBuilderPoolM {

	@ModifyVariable(method = "allocate", at = @At("HEAD"), argsOnly = true)
	private static int skipAllocation(int threadCount) {
		return 0;
	}
}
