/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Points fabric-entity-events-v1's sleep handlers at the sleep bodies NeoForge left in the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) against the remapped guest jar
 * ({@code fabric-entity-events-v1-0.116.17.jar}):
 * <ul>
 * <li>NeoForge's {@code LivingEntity.stopSleeping()} wraps its wake-up body in an Optional lambda, and the byte
 * merge renumbered the lambdas: Fabric's selector {@code lambda$stopSleeping$10} now names the static
 * {@code lambda$stopSleeping$10(BlockPos)Vec3} (the {@code orElseGet} fallback), while the body the handlers were
 * written for — {@code level().getBlockState}, {@code state.setBedOccupied}, {@code BedBlock.findStandUpPosition} —
 * lives in the instance {@code lambda$stopSleeping$12(Lnet/minecraft/core/BlockPos;)V}. The three LivingEntityMixin
 * handlers that name the wake-up lambda ({@code setOccupiedState}, {@code modifyBedForOccupiedState},
 * {@code modifyWakeUpPosition}) are moved to that consumer.
 * <li>Every {@code @At} target in the remapped jar is still spelled in the Yarn names the refmap keys use
 * ({@code Lnet/minecraft/world/World;setBlockState(...)Z}, {@code Lnet/minecraft/block/BedBlock;getDirection(...)},
 * {@code Lnet/minecraft/block/BlockState;get(...)}, {@code Lnet/minecraft/world/World;isDay()Z},
 * {@code Lnet/minecraft/server/network/ServerPlayerEntity;setSpawnPoint(...)V}, ...). Mixin itself resolves those
 * through the refmap at injection time, but {@link MixinRetarget} matches anchors in merged mojmap names, so it never
 * saw them: only {@code hasNoMonstersNearby}'s namespace-neutral {@code Ljava/util/List;isEmpty()Z} was retargeted.
 * Each target is rewritten here to the refmap's answer (full owner+name+desc), guarding that every answer exists.
 * <li>Once the four {@code ServerPlayerEntityMixin} handlers below carry mojmap anchors and name
 * {@code lambda$startSleepInBed$13(Lnet/minecraft/core/BlockPos;)Lcom/mojang/datafixers/util/Either;}, Mixin injects
 * them directly into that body ({@code BlockState.getValue}, {@code ServerPlayer.setRespawnPosition},
 * {@code Level.isDay}, {@code List.isEmpty} are all there).
 * <li>{@code onGetSleepingDirection} and {@code setOccupiedState} still have no direct anchor in the merged base
 * (NeoForge's {@code getBedOrientation} asks {@code BlockState.isBed}/{@code getBedDirection} and
 * {@code startSleeping}/the wake lambda call {@code BlockState.setBedOccupied} instead of {@code BedBlock.getDirection}
 * / {@code Level.setBlock}); after this adapter rewrites the selector/targets, {@link FabricEntityMixinAnchors} (run
 * right after it) converts them to the {@code ModifyReturnValue} and {@code forbric$setBedOccupied} bridge.
 * </ul>
 *
 * <p>{@code -Dforbric.fabricEntitySleep=off} leaves the mixins as fabric-api wrote them.
 */
public final class FabricEntitySleepMixinAdapter {
	/** {@code off} leaves the handlers as they are. */
	public static final String PROPERTY = "forbric.fabricEntitySleep";

	static final String LE_MIXIN = "net/fabricmc/fabric/mixin/entity/event/LivingEntityMixin";
	static final String SP_MIXIN = "net/fabricmc/fabric/mixin/entity/event/ServerPlayerEntityMixin";
	static final String LE_TARGET = "net/minecraft/world/entity/LivingEntity";
	static final String SP_TARGET = "net/minecraft/server/level/ServerPlayer";

	static final String OLD_WAKE_SELECTOR = "lambda$stopSleeping$10";
	static final String WAKE_CONSUMER = "lambda$stopSleeping$12(Lnet/minecraft/core/BlockPos;)V";
	static final String WAKE_FALLBACK =
			"lambda$stopSleeping$10(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/phys/Vec3;";
	static final String SP_SLEEP_SELECTOR =
			"startSleepInBed(Lnet/minecraft/core/BlockPos;)Lcom/mojang/datafixers/util/Either;";
	static final String SP_SLEEP_BODY =
			"lambda$startSleepInBed$13(Lnet/minecraft/core/BlockPos;)Lcom/mojang/datafixers/util/Either;";

	static final String STATE = "net/minecraft/world/level/block/state/BlockState";
	static final String LEVEL = "net/minecraft/world/level/Level";
	static final String BED = "net/minecraft/world/level/block/BedBlock";
	static final String POSITION = "Lnet/minecraft/core/BlockPos;";
	static final String BED_CALL = "(L" + LEVEL + ";" + POSITION + "Lnet/minecraft/world/entity/LivingEntity;Z)V";
	static final String BED_DIRECTION =
			"(Lnet/minecraft/world/level/BlockGetter;" + POSITION + ")Lnet/minecraft/core/Direction;";
	static final String BED_WAKE_UP =
			"(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/level/CollisionGetter;" + POSITION
					+ "Lnet/minecraft/core/Direction;F)Ljava/util/Optional;";

	/** Yarn spellings the remapped guest jar carries in its @At targets, per mixin. */
	static final List<String> LE_YARN_TARGETS = List.of(
			"Lnet/minecraft/world/World;getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/BlockState;",
			"Lnet/minecraft/world/World;setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;I)Z",
			"Lnet/minecraft/block/BedBlock;getDirection(Lnet/minecraft/world/BlockView;Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/util/math/Direction;",
			"Lnet/minecraft/block/BedBlock;findWakeUpPosition(Lnet/minecraft/entity/EntityType;Lnet/minecraft/world/CollisionView;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/math/Direction;F)Ljava/util/Optional;");
	static final List<String> SP_YARN_TARGETS = List.of(
			"Lnet/minecraft/block/BlockState;get(Lnet/minecraft/state/property/Property;)Ljava/lang/Comparable;",
			"Lnet/minecraft/server/network/ServerPlayerEntity;setSpawnPoint(Lnet/minecraft/registry/RegistryKey;Lnet/minecraft/util/math/BlockPos;FZZ)V",
			"Lnet/minecraft/world/World;isDay()Z");

	/** (handler name, descriptor) measured in fabric-entity-events-v1 0.116.17. */
	static final List<String[]> LE_HANDLERS = List.of(
			new String[] {"onGetSleepingDirection",
					"(Lnet/minecraft/world/level/BlockGetter;" + POSITION
							+ "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)"
							+ "Lnet/minecraft/core/Direction;"},
			new String[] {"setOccupiedState",
					"(L" + LEVEL + ";" + POSITION + "L" + STATE + ";I)Z"},
			new String[] {"modifyBedForOccupiedState",
					"(L" + STATE + ";" + POSITION + ")L" + STATE + ";"},
			new String[] {"modifyWakeUpPosition", BED_WAKE_UP});
	static final List<String[]> SP_HANDLERS = List.of(
			new String[] {"redirectSleepDirection",
					"(L" + STATE + ";Lnet/minecraft/world/level/block/state/properties/Property;" + POSITION
							+ ")Ljava/lang/Comparable;"},
			new String[] {"onTrySleepDirectionCheck",
					"(" + POSITION
							+ "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;"
							+ "Lnet/minecraft/core/Direction;)V"},
			new String[] {"onSetSpawnPoint",
					"(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/resources/ResourceKey;" + POSITION
							+ "FZZ)V"},
			new String[] {"redirectDaySleepCheck", "(L" + LEVEL + ";" + POSITION + ")Z"},
			new String[] {"hasNoMonstersNearby", "(Ljava/util/List;" + POSITION + ")Z"});

	private FabricEntitySleepMixinAdapter() {
	}

	/** @return the number of handlers whose selector or anchor spelling was rewritten, 0 when nothing matched */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null) return 0;
		if (LE_MIXIN.equals(mixin.name)) return adaptLiving(mixin, targets);
		if (SP_MIXIN.equals(mixin.name)) return adaptPlayer(mixin, targets);
		return 0;
	}

	private static int adaptLiving(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode host = targets.apply(LE_TARGET);
		if (host == null || host.methods == null) return 0;
		MethodNode consumer = method(host, "lambda$stopSleeping$12", "(" + POSITION + ")V");
		MethodNode fallback = method(host, "lambda$stopSleeping$10",
				"(" + POSITION + ")Lnet/minecraft/world/phys/Vec3;");
		// The stale selector now names the orElseGet fallback; the body the handlers describe is the ifPresent consumer.
		if (consumer == null || (consumer.access & Opcodes.ACC_STATIC) != 0 || fallback == null) return 0;
		if (method(host, "lambda$stopSleeping$10", "(" + POSITION + ")V") != null) return 0;
		if (countCalls(consumer, STATE, "isBed",
				"(Lnet/minecraft/world/level/BlockGetter;" + POSITION
						+ "Lnet/minecraft/world/entity/LivingEntity;)Z") != 1
				|| countCalls(consumer, STATE, "setBedOccupied", BED_CALL) != 1
				|| countCalls(consumer, BED, "findStandUpPosition", BED_WAKE_UP) != 1
				|| countCalls(consumer, LEVEL, "getBlockState", "(" + POSITION + ")L" + STATE + ";") != 1) {
			return 0;
		}
		if (countCalls(fallback, STATE, "setBedOccupied", BED_CALL) != 0) return 0;

		Set<String> answers = answers(mixin, LE_YARN_TARGETS);
		if (answers == null) return 0;
		int changed = 0;
		for (String[] spec : LE_HANDLERS) {
			MethodNode handler = method(mixin, spec[0], spec[1]);
			if (handler == null) continue;
			int result = rewrite(mixin, handler, OLD_WAKE_SELECTOR, WAKE_CONSUMER, answers);
			if (result < 0) return 0;
			changed += result;
		}
		if (changed > 0) {
			ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
					+ ": sleep handlers moved onto LivingEntity.lambda$stopSleeping$12(BlockPos)V and their @At "
					+ "targets resolved to mojmap — the merged wake-up consumer holds the getBlockState / isBed / "
					+ "setBedOccupied / findStandUpPosition calls, the old lambda$stopSleeping$10 selector names the "
					+ "orElseGet fallback, and the raw targets were still Yarn-spelled");
		}
		return changed;
	}

	private static int adaptPlayer(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode host = targets.apply(SP_TARGET);
		if (host == null || host.methods == null) return 0;
		MethodNode body = method(host, "lambda$startSleepInBed$13", "(" + POSITION + ")Lcom/mojang/datafixers/util/Either;");
		if (body == null || (body.access & Opcodes.ACC_STATIC) != 0) return 0;
		if (method(host, "startSleepInBed", "(" + POSITION + ")Lcom/mojang/datafixers/util/Either;") == null) return 0;
		// Proof on the host: the retargeted lambda is the body holding every anchor these handlers ask for.
		if (countCalls(body, STATE, "getValue",
				"(Lnet/minecraft/world/level/block/state/properties/Property;)Ljava/lang/Comparable;") != 1
				|| countCalls(body, "net/minecraft/server/level/ServerPlayer", "setRespawnPosition",
						"(Lnet/minecraft/resources/ResourceKey;" + POSITION + "FZZ)V") != 1
				|| countCalls(body, LEVEL, "isDay", "()Z") != 1
				|| countCalls(body, "java/util/List", "isEmpty", "()Z") != 1) {
			return 0;
		}
		Set<String> answers = answers(mixin, SP_YARN_TARGETS);
		if (answers == null) return 0;
		int changed = 0;
		for (String[] spec : SP_HANDLERS) {
			MethodNode handler = method(mixin, spec[0], spec[1]);
			if (handler == null) continue;
			int result = rewrite(mixin, handler, SP_SLEEP_SELECTOR, SP_SLEEP_BODY, answers);
			if (result < 0) return 0;
			changed += result;
		}
		if (changed > 0) {
			ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
					+ ": sleep handlers moved onto ServerPlayer.lambda$startSleepInBed$13(BlockPos)Either and their "
					+ "@At targets resolved to mojmap — the merged sleep checks live in that lambda, the old selector "
					+ "startSleepInBed only delegates to it, and the raw targets were still Yarn-spelled");
		}
		return changed;
	}

	/** The refmap's answer for every Yarn target of this mixin; null when the refmap cannot answer one. */
	private static Set<String> answers(ClassNode mixin, List<String> yarnTargets) {
		Set<String> resolved = new LinkedHashSet<>();
		for (String yarn : yarnTargets) {
			String answer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, yarn);
			if (answer == null) return null;
			resolved.add(answer);
		}
		return resolved;
	}

	/**
	 * Rewrites one handler's injector annotation in place: {@code method} entries equal {@code oldSelector} become
	 * {@code newSelector}, and every {@code @At} target is resolved through the refmap (or must already be one of the
	 * resolved mojmap answers, or a namespace-neutral JDK descriptor like {@code Ljava/util/List;isEmpty()Z}).
	 *
	 * @return 1 when something changed, 0 when the handler needed no change, -1 when an anchor cannot be accounted for
	 */
	private static int rewrite(ClassNode mixin, MethodNode handler, String oldSelector, String newSelector,
			Set<String> answers) {
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null) return 0;
		boolean changed = false;

		Object rawSelectors = MixinFit.value(injector, "method");
		List<String> selectors = new ArrayList<>(MixinFit.stringList(rawSelectors));
		if (selectors.isEmpty()) return 0;
		for (int i = 0; i < selectors.size(); i++) {
			if (oldSelector.equals(selectors.get(i))) {
				selectors.set(i, newSelector);
				changed = true;
			}
		}
		if (changed) set(injector, "method", new ArrayList<>(selectors));

		for (AnnotationNode at : MixinFit.atNodes(injector)) {
			Object value = MixinFit.value(at, "target");
			if (!(value instanceof String spelled) || spelled.isEmpty()) continue;
			String answer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, spelled);
			if (answer != null) {
				if (!answer.equals(spelled)) {
					set(at, "target", answer);
					changed = true;
				}
			} else if (!answers.contains(spelled) && !spelled.startsWith("Ljava/")) {
				return -1;
			}
		}
		return changed ? 1 : 0;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		if (annotation.values == null) annotation.values = new ArrayList<>();
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.set(i + 1, value);
				return;
			}
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode m : owner.methods) {
			if (name.equals(m.name) && desc.equals(m.desc)) return m;
		}
		return null;
	}

	private static int countCalls(MethodNode method, String owner, String name, String desc) {
		int count = 0;
		if (method.instructions == null) return 0;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof MethodInsnNode call && owner.equals(call.owner)
					&& name.equals(call.name) && desc.equals(call.desc)) {
				count++;
			}
		}
		return count;
	}
}
