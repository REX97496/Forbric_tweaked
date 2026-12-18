/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Points fabric-lifecycle-events-v1's client block-entity unload redirect at the Map.remove the merged
 * {@code LevelChunk.getBlockEntity} really performs.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) against the remapped guest jar
 * ({@code fabric-lifecycle-events-v1-0.116.17.jar}):
 * <ul>
 * <li>The client {@code WorldChunkMixin.onRemoveBlockEntity(Map,Object)} is a {@code @Redirect} on
 * {@code Map.remove(Object)Object} in {@code LevelChunk.getBlockEntity(BlockPos,EntityCreationType)}, with a
 * {@code @Slice(from=@At(INVOKE, WorldChunk.createBlockEntity(BlockPos)BlockEntity))}. Its handler fires
 * {@code ClientBlockEntityEvents.BLOCK_ENTITY_UNLOAD} for the removed entry.
 * <li>The merged {@code getBlockEntity} has two {@code Map.remove(Object)Object} calls, both before
 * {@code createBlockEntity}: the first (offset 30) drops a stale block entity from {@code blockEntities} after
 * {@code BlockEntity.isRemoved()}, the second (offset 47) pulls pending NBT from {@code pendingBlockEntities} and casts
 * it to {@code CompoundTag}. The slice starting at {@code createBlockEntity} contains neither call, so Mixin leaves the
 * handler unattached ({@code final handler references=0}).
 * <li>Redirecting the first {@code Map.remove} (ordinal 0) restores the unload callback without touching the pending
 * NBT remove, which would fail the handler's cast to {@code BlockEntity}.
 * </ul>
 *
 * <p>{@code -Dforbric.fabricLifecycle=off} leaves the mixin as fabric-api wrote it.
 */
public final class FabricLifecycleMixinAdapter {
	/** {@code off} leaves the handlers as they are. */
	public static final String PROPERTY = "forbric.fabricLifecycle";

	static final String MIXIN = "net/fabricmc/fabric/mixin/event/lifecycle/client/WorldChunkMixin";
	static final String TARGET = "net/minecraft/world/level/chunk/LevelChunk";
	static final String HANDLER = "onRemoveBlockEntity";
	static final String HANDLER_DESC = "(Ljava/util/Map;Ljava/lang/Object;)Ljava/lang/Object;";
	static final String GET_BLOCK_ENTITY_DESC = "(Lnet/minecraft/core/BlockPos;"
			+ "Lnet/minecraft/world/level/chunk/LevelChunk$EntityCreationType;)"
			+ "Lnet/minecraft/world/level/block/entity/BlockEntity;";
	static final String MAP_REMOVE_DESC = "(Ljava/lang/Object;)Ljava/lang/Object;";
	static final String CREATE_BLOCK_ENTITY_DESC = "(Lnet/minecraft/core/BlockPos;)"
			+ "Lnet/minecraft/world/level/block/entity/BlockEntity;";

	private FabricLifecycleMixinAdapter() {
	}

	/** @return 1 when the redirect was widened to the real stale-entity remove, 0 when nothing matched */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null || !MIXIN.equals(mixin.name)) return 0;
		MethodNode handler = method(mixin, HANDLER, HANDLER_DESC);
		if (handler == null) return 0;
		AnnotationNode redirect = MixinFit.injectorOf(handler);
		if (redirect == null || !"Lorg/spongepowered/asm/mixin/injection/Redirect;".equals(redirect.desc)) return 0;
		if (!MixinFit.stringList(MixinFit.value(redirect, "method"))
				.equals(List.of("getBlockEntity" + GET_BLOCK_ENTITY_DESC))) {
			return 0;
		}
		List<AnnotationNode> ats = MixinFit.atNodes(redirect);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.getFirst();
		if (!"Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;".equals(MixinFit.value(at, "target"))) {
			return 0;
		}
		Object slice = MixinFit.value(redirect, "slice");
		if (slice == null) return 0;

		ClassNode host = targets.apply(TARGET);
		MethodNode body = host == null ? null : method(host, "getBlockEntity", GET_BLOCK_ENTITY_DESC);
		if (body == null || !hasTwoRemovesWithTrailingPendingCast(body)) return 0;

		remove(redirect, "slice");
		set(at, "ordinal", 0);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": block-entity unload redirect now targets the first Map.remove of LevelChunk.getBlockEntity — "
				+ "the merged method removes the stale block entity before createBlockEntity, while the old slice "
				+ "started after it and matched nothing (the second remove drops pending NBT, not a BlockEntity)");
		return 1;
	}

	/**
	 * The merged body must remove the stale block entity before creating one, followed later by the pending-NBT remove.
	 * Measuring the two calls keeps the redirect ordinal 0 on the stale-entity map when the host changes.
	 */
	private static boolean hasTwoRemovesWithTrailingPendingCast(MethodNode body) {
		if (body.instructions == null) return false;
		List<AbstractInsnNode> removes = new ArrayList<>();
		int isRemoved = -1;
		int create = -1;
		int index = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode call) {
				if ("java/util/Map".equals(call.owner) && "remove".equals(call.name)
						&& MAP_REMOVE_DESC.equals(call.desc)) {
					removes.add(insn);
				} else if ("net/minecraft/world/level/block/entity/BlockEntity".equals(call.owner)
						&& "isRemoved".equals(call.name) && "()Z".equals(call.desc)) {
					isRemoved = index;
				} else if (TARGET.equals(call.owner) && "createBlockEntity".equals(call.name)
						&& CREATE_BLOCK_ENTITY_DESC.equals(call.desc)) {
					create = index;
				}
			}
			index++;
		}
		if (removes.size() != 2 || isRemoved < 0 || create < 0) return false;
		int first = body.instructions.indexOf(removes.get(0));
		int second = body.instructions.indexOf(removes.get(1));
		if (!(isRemoved < first && first < second && second < create)) return false;
		// The pending-NBT remove is followed by a cast to CompoundTag; the stale-entity remove is followed by pop/null.
		AbstractInsnNode after = removes.get(1);
		for (int i = 0; i < 4 && after != null; i++) {
			after = after.getNext();
			if (after instanceof TypeInsnNode cast && "net/minecraft/nbt/CompoundTag".equals(cast.desc)) return true;
			if (after instanceof MethodInsnNode) break;
		}
		return false;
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

	private static void remove(AnnotationNode annotation, String key) {
		if (annotation.values == null) return;
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.remove(i);
				annotation.values.remove(i);
				return;
			}
		}
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode m : owner.methods) {
			if (name.equals(m.name) && desc.equals(m.desc)) return m;
		}
		return null;
	}
}
