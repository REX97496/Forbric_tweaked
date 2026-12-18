/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import java.util.List;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import net.forbric.api.CompatibilityFinding;
import net.forbric.api.CompatibilityFindings;
import net.forbric.kernel.util.ForbricLog;

/**
 * Adds the caller's proven entity data to the spawner hook: ValueInput on 26.2, and the CompoundTag the entity
 * was loaded from on 1.21.1; register after the legacy merged-base repair.
 */
public final class SpawnerFinalizeInjector implements ClassTransformer {
	static final String PROPERTY = "forbric.spawnerFinalize";
	private static boolean enabled() { return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on")); }
	static final String TARGET = "net.minecraft.world.level.BaseSpawner";
	static final String HOST_DESC = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)V";
	static final String NEO = "net/neoforged/neoforge/event/EventHooks";
	static final String RUNTIME = "net/forbric/kernel/runtime/KernelSpawnerFinalize";
	static final String FORGE = "net/minecraftforge/event/ForgeEventFactory";
	static final String FORGE_HOOK = "onFinalizeSpawnSpawner";
	static final String FORGE_DESC = "(Lnet/minecraft/world/entity/Mob;Lnet/minecraft/world/level/ServerLevelAccessor;"
			+ "Lnet/minecraft/world/DifficultyInstance;Lnet/minecraft/world/entity/SpawnGroupData;"
			+ "Lnet/minecraft/world/level/storage/ValueInput;Lnet/minecraft/world/level/BaseSpawner;)"
			+ "Lnet/minecraftforge/event/entity/living/MobSpawnEvent$FinalizeSpawn;";
	static final String INPUT = "Lnet/minecraft/world/level/storage/ValueInput;";
	/** 1.21.1 has no ValueInput: its entity loader and Forge spawner hook both take the loaded CompoundTag. */
	static final String TAG_INPUT = "Lnet/minecraft/nbt/CompoundTag;";
	static final String SPAWN_DATA = "net/minecraft/world/level/SpawnData";
	static final String GET_ENTITY_TO_SPAWN = "getEntityToSpawn";
	static final String GET_ENTITY_TO_SPAWN_DESC = "()" + TAG_INPUT;
	static final String OLD_DESC = "(Lnet/minecraft/world/entity/Mob;Lnet/minecraft/world/level/ServerLevelAccessor;"
			+ "Lnet/minecraft/world/DifficultyInstance;Lnet/minecraft/world/entity/EntitySpawnReason;"
			+ "Lnet/minecraft/world/entity/SpawnGroupData;Lnet/neoforged/neoforge/common/extensions/IOwnedSpawner;Z)"
			+ "Lnet/neoforged/neoforge/event/entity/living/FinalizeSpawnEvent;";
	static final String NEW_DESC = OLD_DESC.replace(")", INPUT + ")");
	/**
	 * The same hook spelled with the spawn-reason type this line actually has. 26.2 names it
	 * {@code EntitySpawnReason}; 1.21.1 has no such class and calls the parameter {@code MobSpawnType}, so a base
	 * built from 1.21.1 carries the second spelling and the first one matches nothing.
	 */
	static final String REASON_TYPES = "Lnet/minecraft/world/entity/EntitySpawnReason;";
	static final String TYPE_ALTERNATIVE = "Lnet/minecraft/world/entity/MobSpawnType;";
	static final String OLD_DESC_LEGACY = OLD_DESC.replace(REASON_TYPES, TYPE_ALTERNATIVE);
	static final String NEW_DESC_LEGACY = OLD_DESC_LEGACY.replace(")", INPUT + ")");
	static final String NEW_DESC_LEGACY_TAG = OLD_DESC_LEGACY.replace(")", TAG_INPUT + ")");
	static final String CREATE_DESC = "(Lnet/minecraft/util/ProblemReporter;Lnet/minecraft/core/HolderLookup$Provider;"
			+ "Lnet/minecraft/nbt/CompoundTag;)" + INPUT;
	static final String ENTITY_LOAD_DESC = "(" + INPUT + "Lnet/minecraft/world/level/Level;"
			+ "Lnet/minecraft/world/entity/EntitySpawnReason;Lnet/minecraft/world/entity/EntityProcessor;)Lnet/minecraft/world/entity/Entity;";

	@Override public String name() { return "forbric-spawner-finalize-input"; }
	@Override public AnchorSet anchors() {
		if (!enabled()) return AnchorSet.scanned("spawner input repair explicitly disabled with -D" + PROPERTY + "=off");
		// HEDGE, not REQUIRED: a base with no recognized input shape is declined with a finding instead of guessing.
		// 26.2 supplies ValueInput from TagValueInput.create; 1.21.1 has no ValueInput and supplies the CompoundTag
		// produced by SpawnData.getEntityToSpawn, the same tag EntityType.loadEntityRecursive hydrated the mob from.
		return AnchorSet.of(new AnchorSet.Anchor(TARGET, AnchorSet.Severity.HEDGE,
				"spawner listeners need the caller's real entity input before mob initialization: ValueInput on 26.2, "
						+ "the loaded CompoundTag on 1.21.1"));
	}

	@Override public byte[] transform(String className, byte[] bytes, TransformContext context) {
		if (!enabled()) return bytes;
		if (!TARGET.equals(className) || bytes == null || bytes.length == 0) return bytes;
		ClassNode node = new ClassNode(); new ClassReader(bytes).accept(node, 0);
		if (!TARGET.replace('.', '/').equals(node.name)) return bytes;
		List<MethodNode> methods = node.methods.stream().filter(m -> m.name.equals("serverTick") && m.desc.equals(HOST_DESC)).toList();
		if (methods.size() != 1) return declined(bytes, "serverTick declaration is missing or ambiguous");
		MethodNode host = methods.getFirst();
		if ((host.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return declined(bytes, "serverTick is not a concrete instance method");
		if (carriesForgeFinalize(host)) return standDown(bytes);
		MethodInsnNode target = null;
		int count = 0;
		for (AbstractInsnNode instruction : host.instructions) {
			if (!(instruction instanceof MethodInsnNode call) || !call.name.equals("finalizeMobSpawnSpawner")) continue;
			if (call.owner.equals(RUNTIME) && (call.desc.equals(NEW_DESC) || call.desc.equals(NEW_DESC_LEGACY)
					|| call.desc.equals(NEW_DESC_LEGACY_TAG))) return bytes;
			if (call.owner.equals(RUNTIME) || call.owner.equals(NEO)) { target = call; count++; }
		}
		if (count != 1 || target.getOpcode() != Opcodes.INVOKESTATIC || target.itf
				|| !(target.desc.equals(OLD_DESC) || target.desc.equals(OLD_DESC_LEGACY))) {
			return declined(bytes, "expected exactly one descriptor-matching native or legacy hook");
		}
		if (nextReal(target) == null || nextReal(target).getOpcode() != Opcodes.POP) return declined(bytes, "the native event result is no longer discarded at this caller");
		boolean legacyTag = target.desc.equals(OLD_DESC_LEGACY);
		int inputSlot;
		try { inputSlot = legacyTag ? tagSlot(node.name, host, target) : inputSlot(node.name, host, target); }
		catch (AnalyzerException malformed) { return declined(bytes, "cannot establish the caller's data flow: " + malformed.getMessage()); }
		if (inputSlot < 0) return declined(bytes, legacyTag
				? "no unique live CompoundTag from SpawnData.getEntityToSpawn reaches the hook"
				: "no unique live ValueInput from TagValueInput.create reaches the hook");
		host.instructions.insertBefore(target, new VarInsnNode(Opcodes.ALOAD, inputSlot));
		target.owner = RUNTIME; target.desc = legacyTag ? NEW_DESC_LEGACY_TAG : NEW_DESC;
		host.maxStack++;
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS); node.accept(writer);
		ForbricLog.info(legacyTag
				? "[Forbric/Spawner] finalization now supplies the loaded entity CompoundTag before both event families decide"
				: "[Forbric/Spawner] finalization now supplies the proven ValueInput before both event families decide");
		return writer.toByteArray();
	}

	/**
	 * Whether the caller already posts MinecraftForge's finalize event itself, as a base that restored the call
	 * would. The kernel entry dispatches Forge and finalizes the mob once; routing NeoForge's call there as well
	 * would post Forge's event a second time and could finalize twice. The legacy repair asks the same question.
	 */
	static boolean carriesForgeFinalize(MethodNode host) {
		for (AbstractInsnNode instruction : host.instructions) {
			if (instruction instanceof MethodInsnNode call && call.owner.equals(FORGE) && call.name.equals(FORGE_HOOK)) return true;
		}
		return false;
	}

	/** SourceInterpreter preserves each reaching ASTORE, including branch/handler joins and overwrites. */
	private static int inputSlot(String owner, MethodNode host, MethodInsnNode target) throws AnalyzerException {
		Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter()).analyze(owner, host);
		Frame<SourceValue> atCall = frames[host.instructions.indexOf(target)];
		if (atCall == null || atCall.getStackSize() < 7) return -1;
		MethodInsnNode entityLoad = producer(host, frames, atCall.getStack(atCall.getStackSize() - 7));
		if (entityLoad == null || entityLoad.getOpcode() != Opcodes.INVOKESTATIC || entityLoad.itf
				|| !entityLoad.owner.equals("net/minecraft/world/entity/EntityType")
				|| !entityLoad.name.equals("loadEntityRecursive") || !entityLoad.desc.equals(ENTITY_LOAD_DESC)) return -1;
		Frame<SourceValue> atEntityLoad = frames[host.instructions.indexOf(entityLoad)];
		if (atEntityLoad == null || atEntityLoad.getStackSize() < 4) return -1;
		MethodInsnNode inputCreated = producer(host, frames, atEntityLoad.getStack(atEntityLoad.getStackSize() - 4));
		if (inputCreated == null || inputCreated.getOpcode() != Opcodes.INVOKESTATIC || inputCreated.itf
				|| !inputCreated.owner.equals("net/minecraft/world/level/storage/TagValueInput")
				|| !inputCreated.name.equals("create") || !inputCreated.desc.equals(CREATE_DESC)) return -1;
		int found = -1;
		for (int slot = 0; slot < atCall.getLocals(); slot++) {
			if (producer(host, frames, atCall.getLocal(slot)) != inputCreated) continue;
			if (found >= 0) return -1;
			found = slot;
		}
		return found;
	}

	/** 1.21.1: find the one live local holding the CompoundTag produced by {@code SpawnData.getEntityToSpawn()}. */
	private static int tagSlot(String owner, MethodNode host, MethodInsnNode target) throws AnalyzerException {
		Frame<SourceValue>[] frames = new Analyzer<>(new SourceInterpreter()).analyze(owner, host);
		Frame<SourceValue> atCall = frames[host.instructions.indexOf(target)];
		if (atCall == null) return -1;
		int found = -1;
		for (int slot = 0; slot < atCall.getLocals(); slot++) {
			MethodInsnNode produced = producer(host, frames, atCall.getLocal(slot));
			if (produced == null || produced.getOpcode() != Opcodes.INVOKEVIRTUAL || produced.itf
					|| !produced.owner.equals(SPAWN_DATA) || !produced.name.equals(GET_ENTITY_TO_SPAWN)
					|| !produced.desc.equals(GET_ENTITY_TO_SPAWN_DESC)) continue;
			if (found >= 0) return -1;
			found = slot;
		}
		return found;
	}

	/** Follow only unambiguous local copies/casts, never guess a value after a control-flow join. */
	private static MethodInsnNode producer(MethodNode host, Frame<SourceValue>[] frames, SourceValue value) {
		Set<AbstractInsnNode> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		while (value != null && value.insns.size() == 1) {
			AbstractInsnNode source = value.insns.iterator().next();
			if (!visited.add(source)) return null;
			if (source instanceof MethodInsnNode call) return call;
			Frame<SourceValue> before = frames[host.instructions.indexOf(source)];
			if (before == null) return null;
			if (source instanceof VarInsnNode variable && variable.getOpcode() == Opcodes.ALOAD) {
				value = before.getLocal(variable.var);
			} else if ((source instanceof VarInsnNode variable && variable.getOpcode() == Opcodes.ASTORE)
					|| (source instanceof TypeInsnNode type && type.getOpcode() == Opcodes.CHECKCAST)) {
				if (before.getStackSize() == 0) return null;
				value = before.getStack(before.getStackSize() - 1);
			} else return null;
		}
		return null;
	}

	private static AbstractInsnNode nextReal(AbstractInsnNode instruction) {
		AbstractInsnNode next = instruction.getNext();
		while (next != null && next.getOpcode() < 0) next = next.getNext();
		return next;
	}
	/**
	 * No reviewed shape exists for a caller carrying both native finalize hooks, so nothing is proved about it
	 * except that adding a kernel dispatch would duplicate Forge's. Leave it native and say what is unknown.
	 */
	private static byte[] standDown(byte[] bytes) {
		String reason = "The spawner caller already contains MinecraftForge's own finalize hook next to NeoForge's; the kernel adds no second Forge dispatch or finalization, and whether this caller finalizes the mob exactly once has not been proved.";
		CompatibilityFindings.record(new CompatibilityFinding("spawner-finalize-direct-composition", "forbric", "Spawner finalization",
				"SpawnerFinalizeInjector", CompatibilityFinding.Confidence.SUSPECTED, false, reason, List.of(TARGET + "#serverTick" + HOST_DESC, reason)));
		return bytes;
	}

	private static byte[] declined(byte[] bytes, String reason) {
		CompatibilityFindings.record(new CompatibilityFinding("spawner-finalize-callsite", "forbric", "Spawner finalization",
				"SpawnerFinalizeInjector", CompatibilityFinding.Confidence.SUSPECTED, false,
				"The spawner input repair declined an unfamiliar caller: " + reason, List.of(TARGET + "#serverTick", reason)));
		return bytes;
	}
}
