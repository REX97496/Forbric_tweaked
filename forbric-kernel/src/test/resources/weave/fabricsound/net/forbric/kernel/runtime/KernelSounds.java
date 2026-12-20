package net.forbric.kernel.runtime;

import java.util.concurrent.CompletableFuture;

import net.fabricmc.fabric.api.client.sound.v1.FabricSoundInstance;
import net.minecraft.client.resources.sounds.Sound;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundBufferLibrary;

/**
 * Hand-written stand-in, not game code: the weave fixture's copy of the kernel helper {@code FabricSoundContractTransformer}
 * writes into the merged sound instance. The shipped helper uses reflection and falls back to the library; here the
 * fixture's Fabric instance always answers, which is the path this test exercises.
 */
public final class KernelSounds {
	private KernelSounds() {}

	public static CompletableFuture<?> stream(SoundInstance self, SoundBufferLibrary library, Sound sound, boolean looping) {
		if (self instanceof FabricSoundInstance fabric) return fabric.getAudioStream(library, sound.getPath(), looping);
		return library.getStream(sound.getPath(), looping);
	}
}
