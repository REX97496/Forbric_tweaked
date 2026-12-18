/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Keeps fabric-block-api-v1's two block hooks alive on the merged base, where NeoForge changed the members
 * both of them name:
 * <ul>
 * <li>{@code ChunkSectionMixin.modifyAirCheck} redirects {@code BlockState.isAir()} inside
 * {@code LevelChunkSection.setBlockState}; the merged body calls {@code BlockState.isEmpty()} instead
 * (offset 58 and 115), whose NeoForge default ({@code IBlockStateExtension.isEmpty()} ->
 * {@code IBlockExtension.isEmpty(BlockState)}) is the very same {@code AIR || CAVE_AIR || VOID_AIR} check the
 * Fabric handler performs. The redirect target moves to {@code BlockState.isEmpty()} (both call sites).
 * <li>{@code LivingEntityMixin.allowTaggedBlocksForTrapdoorClimbing} injects into
 * {@code LivingEntity.trapdoorUsableAsLadder}, which no merged method calls any more: NeoForge's
 * {@code LivingEntity.onClimbable} asks {@code CommonHooks.isLivingOnLadder}, which goes through
 * {@code BlockState.isLadder -> Block.isLadder -> TrapDoorBlock.isLadder(BlockState, LevelReader, BlockPos,
 * LivingEntity)} and that body is the merged replacement of {@code trapdoorUsableAsLadder} (OPEN check ->
 * {@code pos.below()} -> {@code level.getBlockState} -> {@code belowBlock.makesOpenTrapdoorAboveClimbable}).
 * The mixin is re-pointed at {@code TrapDoorBlock}: its {@code @Mixin} target, the handler's method selector,
 * its {@code @At(INVOKE_ASSIGN)} target ({@code LevelReader.getBlockState}) and the handler's parameter list
 * ({@code (BlockState state, LevelReader level, BlockPos pos, LivingEntity entity, CallbackInfoReturnable,
 * BlockState belowState)}; the last one keeps the MixinExtras {@code @Local(ordinal=1)} sugar) are rewritten;
 * the handler body keeps its tag check and only shifts the three slots it read (state 2->1, cir 3->5,
 * belowState 4->6).
 * </ul>
 *
 * <p>{@code -Dforbric.fabricBlockApi=off} leaves both mixins as written.
 */
public final class FabricBlockApiMixinAdapter {
	/** {@code off} leaves the anchors as written. */
	public static final String PROPERTY = "forbric.fabricBlockApi";

	static final String MIXIN_SECTION = "net/fabricmc/fabric/mixin/block/ChunkSectionMixin";
	static final String MIXIN_LIVING = "net/fabricmc/fabric/mixin/block/LivingEntityMixin";
	static final String TARGET_SECTION = "net/minecraft/world/level/chunk/LevelChunkSection";
	static final String TARGET_TRAPDOOR = "net/minecraft/world/level/block/TrapDoorBlock";
	static final String TARGET_LIVING = "net/minecraft/world/entity/LivingEntity";

	private static final String STATE = "Lnet/minecraft/world/level/block/state/BlockState;";
	private static final String POS = "Lnet/minecraft/core/BlockPos;";
	private static final String LEVEL_READER = "Lnet/minecraft/world/level/LevelReader;";
	private static final String LIVING = "Lnet/minecraft/world/entity/LivingEntity;";
	private static final String CIR = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
	private static final String SET_BLOCK_STATE_DESC = "(III" + STATE + "Z)" + STATE;
	private static final String YARN_AIR = "Lnet/minecraft/block/BlockState;isAir()Z";
	private static final String MOJMAP_AIR = STATE + "isAir()Z";
	private static final String MOJMAP_EMPTY = STATE + "isEmpty()Z";
	private static final String OLD_TRAPDOOR_DESC = "(" + POS + STATE + CIR + STATE + ")V";
	private static final String NEW_TRAPDOOR_DESC = "(" + STATE + LEVEL_READER + POS + LIVING + CIR + STATE + ")V";
	private static final String OLD_LADDER_SEL = "trapdoorUsableAsLadder(" + POS + STATE + ")Z";
	private static final String LIVE_LADDER_SEL = "isLadder(" + STATE + LEVEL_READER + POS + LIVING + ")Z";
	private static final String LIVE_GETBLOCKSTATE = LEVEL_READER + "getBlockState(" + POS + ")" + STATE;
	private static final String YARN_GETBLOCKSTATE = "Lnet/minecraft/world/World;getBlockState(Lnet/minecraft/util/math/BlockPos;)Lnet/minecraft/block/BlockState;";
	private static final String LOCAL_SUGAR = "Lcom/llamalad7/mixinextras/sugar/Local;";

	private FabricBlockApiMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (MIXIN_SECTION.equals(mixin.name)) return adaptSection(mixin, targets);
		if (MIXIN_LIVING.equals(mixin.name)) return adaptLiving(mixin, targets);
		return 0;
	}

	private static int adaptSection(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode target = targets.apply(TARGET_SECTION);
		if (target == null) return 0;
		MethodNode host = method(target, "setBlockState", SET_BLOCK_STATE_DESC);
		if (host == null) return 0;
		// proof: the merged body calls isEmpty (twice) and no longer calls isAir
		if (calls(host, MOJMAP_EMPTY) < 1 || calls(host, MOJMAP_AIR) != 0) return 0;
		MethodNode handler = method(mixin, "modifyAirCheck", "(" + STATE + ")Z");
		if (handler == null) return 0;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null || !"Lorg/spongepowered/asm/mixin/injection/Redirect;".equals(injector.desc)) return 0;
		List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
		if (selectors.size() != 1 || !selectors.get(0).equals("setBlockState" + SET_BLOCK_STATE_DESC)) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.value(at, "value"))) return 0;
		Object spelled = MixinFit.value(at, "target");
		if (!(spelled instanceof String s)) return 0;
		String yarnAnswer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_AIR);
		boolean targetOk = s.equals(YARN_AIR) || s.equals(MOJMAP_AIR)
				|| (yarnAnswer != null && (s.equals(yarnAnswer) || yarnAnswer.equals(MOJMAP_AIR)));
		if (!targetOk) return 0;
		set(at, "target", MOJMAP_EMPTY);
		ForbricLog.info("[Forbric/Mixin] %s: modifyAirCheck redirect moved from BlockState.isAir to"
				+ " BlockState.isEmpty - the merged LevelChunkSection.setBlockState calls isEmpty, whose NeoForge"
				+ " default is the same AIR/CAVE_AIR/VOID_AIR check", mixin.name.replace('/', '.'));
		return 1;
	}

	private static int adaptLiving(ClassNode mixin, Function<String, ClassNode> targets) {
		if (!List.of(TARGET_LIVING).equals(MixinFit.mixinTargets(mixin))) return 0;
		ClassNode target = targets.apply(TARGET_TRAPDOOR);
		if (target == null) return 0;
		MethodNode live = method(target, "isLadder",
				"(" + STATE + LEVEL_READER + POS + LIVING + ")Z");
		if (live == null || calls(live, LIVE_GETBLOCKSTATE) != 1) return 0;
		MethodNode handler = method(mixin, "allowTaggedBlocksForTrapdoorClimbing", OLD_TRAPDOOR_DESC);
		if (handler == null) return 0;
		AnnotationNode injector = MixinFit.injectorOf(handler);
		if (injector == null || !"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(injector.desc)) return 0;
		List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
		if (selectors.size() != 1) return 0;
		String selector = selectors.get(0);
		if (!selector.equals(OLD_LADDER_SEL)) {
			String resolved = MixinCapturedLocalsShim.refmapAnswer(mixin.name, selector);
			if (resolved == null || !resolved.endsWith(";" + OLD_LADDER_SEL)) return 0;
		}
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE_ASSIGN".equals(MixinFit.value(at, "value"))) return 0;
		Object spelled = MixinFit.value(at, "target");
		if (!(spelled instanceof String s)) return 0;
		String yarnAnswer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_GETBLOCKSTATE);
		if (!s.equals(YARN_GETBLOCKSTATE) && (yarnAnswer == null || !s.equals(yarnAnswer))) return 0;
		if (!Boolean.TRUE.equals(MixinFit.value(injector, "cancellable"))) return 0;
		if (handler.invisibleParameterAnnotations == null || handler.invisibleParameterAnnotations.length != 4
				|| handler.invisibleParameterAnnotations[3] == null
				|| handler.invisibleParameterAnnotations[3].stream().noneMatch(a -> LOCAL_SUGAR.equals(a.desc))) {
			return 0;
		}
		if (handler.visibleParameterAnnotations != null && handler.visibleParameterAnnotations.length != 4) return 0;
		if (!slotsOnly(handler, 2, 3, 4)) return 0;
		AnnotationNode mixinAnn = mixinAnnotation(mixin);
		if (mixinAnn == null) return 0;

		// every proof passed - rewrite the mixin onto TrapDoorBlock.isLadder(BlockState, LevelReader, BlockPos, LivingEntity)
		retargetMixin(mixinAnn, TARGET_LIVING, TARGET_TRAPDOOR);
		set(injector, "method", new ArrayList<>(List.of(LIVE_LADDER_SEL)));
		set(at, "target", LIVE_GETBLOCKSTATE);

		LocalVariableNode template = handler.localVariables == null || handler.localVariables.isEmpty()
				? null : handler.localVariables.get(0);
		handler.desc = NEW_TRAPDOOR_DESC;
		handler.signature = null;
		for (AbstractInsnNode insn : handler.instructions.toArray()) {
			if (insn instanceof VarInsnNode var) {
				var.var = var.var == 2 ? 1 : var.var == 3 ? 5 : var.var == 4 ? 6 : var.var;
			}
		}
		if (template != null) {
			List<LocalVariableNode> lvs = new ArrayList<>();
			lvs.add(new LocalVariableNode("this", "L" + mixin.name + ";", null, template.start, template.end, 0));
			lvs.add(new LocalVariableNode("state", STATE, null, template.start, template.end, 1));
			lvs.add(new LocalVariableNode("level", LEVEL_READER, null, template.start, template.end, 2));
			lvs.add(new LocalVariableNode("pos", POS, null, template.start, template.end, 3));
			lvs.add(new LocalVariableNode("entity", LIVING, null, template.start, template.end, 4));
			lvs.add(new LocalVariableNode("info", CIR, null, template.start, template.end, 5));
			lvs.add(new LocalVariableNode("belowState", STATE, null, template.start, template.end, 6));
			handler.localVariables = lvs;
		}
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] params = new List[6];
		params[5] = handler.invisibleParameterAnnotations[3];
		handler.invisibleParameterAnnotations = params;
		handler.invisibleAnnotableParameterCount = 6;
		if (handler.visibleParameterAnnotations != null) {
			@SuppressWarnings("unchecked")
			List<AnnotationNode>[] visible = new List[6];
			handler.visibleParameterAnnotations = visible;
			handler.visibleAnnotableParameterCount = 6;
		}
		if (handler.parameters != null && handler.parameters.size() == 4) {
			List<ParameterNode> names = new ArrayList<>();
			names.add(new ParameterNode("state", 0));
			names.add(new ParameterNode("level", 0));
			names.add(new ParameterNode("pos", 0));
			names.add(new ParameterNode("entity", 0));
			names.add(new ParameterNode("info", 0));
			names.add(new ParameterNode("belowState", 0));
			handler.parameters = names;
		}
		handler.maxLocals = Math.max(handler.maxLocals, 7);
		ForbricLog.info("[Forbric/Mixin] %s: allowTaggedBlocksForTrapdoorClimbing moved from LivingEntity."
				+ "trapdoorUsableAsLadder to TrapDoorBlock.isLadder(BlockState, LevelReader, BlockPos, LivingEntity) -"
				+ " NeoForge's onClimbable reaches trapdoors through CommonHooks.isLivingOnLadder and the old helper"
				+ " has no callers; handler now takes (state, level, pos, entity, cir, belowState)", mixin.name.replace('/', '.'));
		return 1;
	}

	private static AnnotationNode mixinAnnotation(ClassNode mixin) {
		for (List<AnnotationNode> list : new List[] {mixin.invisibleAnnotations, mixin.visibleAnnotations}) {
			if (list == null) continue;
			for (AnnotationNode a : list) {
				if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(a.desc)) return a;
			}
		}
		return null;
	}

	private static void retargetMixin(AnnotationNode mixinAnn, String oldInternal, String newInternal) {
		for (int i = 0; i < mixinAnn.values.size(); i += 2) {
			String key = (String) mixinAnn.values.get(i);
			if (!"value".equals(key) && !"targets".equals(key)) continue;
			Object value = mixinAnn.values.get(i + 1);
			if (value instanceof Type type) {
				if (oldInternal.equals(type.getInternalName())) {
					mixinAnn.values.set(i + 1, Type.getObjectType(newInternal));
				}
			} else if (value instanceof List<?> list) {
				@SuppressWarnings("unchecked")
				List<Object> out = new ArrayList<>((List<Object>) list);
				for (int j = 0; j < out.size(); j++) {
					Object element = out.get(j);
					if (element instanceof Type type && oldInternal.equals(type.getInternalName())) {
						out.set(j, Type.getObjectType(newInternal));
					} else if (element instanceof String s
							&& oldInternal.replace('/', '.').equals(s.trim())) {
						out.set(j, newInternal.replace('/', '.'));
					}
				}
				mixinAnn.values.set(i + 1, out);
			} else if (value instanceof String s && oldInternal.replace('/', '.').equals(s.trim())) {
				mixinAnn.values.set(i + 1, newInternal.replace('/', '.'));
			}
		}
	}

	private static boolean slotsOnly(MethodNode body, int... allowed) {
		for (AbstractInsnNode insn : body.instructions.toArray()) {
			if (!(insn instanceof VarInsnNode var)) continue;
			boolean ok = var.var == 0;
			for (int slot : allowed) if (var.var == slot) ok = true;
			if (!ok) return false;
		}
		return true;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	private static int calls(MethodNode body, String selector) {
		int count = 0;
		int paren = selector.indexOf('(');
		int semi = selector.lastIndexOf(';', paren);
		if (paren <= 0 || semi <= 0) return 0;
		String owner = selector.substring(1, semi);
		String name = selector.substring(semi + 1, paren);
		String desc = selector.substring(paren);
		for (AbstractInsnNode insn : body.instructions.toArray()) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
					&& call.desc.equals(desc)) {
				count++;
			}
		}
		return count;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		for (int i = 0; i < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.set(i + 1, value);
				return;
			}
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}
}
