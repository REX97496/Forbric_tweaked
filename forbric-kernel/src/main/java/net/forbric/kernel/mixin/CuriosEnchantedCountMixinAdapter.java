/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Moves Curios' {@code MixinEnchantedCountIncreaseFunction.curios$applyEnchantBonus} {@code @ModifyVariable}
 * index from 5 to 4 on the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c -l}): {@code EnchantedCountIncreaseFunction.run}
 * calls {@code EnchantmentHelper.getEnchantmentLevel(Holder, LivingEntity)I} at offset 57 and stores the result
 * with {@code istore 4} at offset 60 ({@code LocalVariableTable}: slot 4 is the int {@code i}, 14..111). Slot 5
 * is the attacker-derived {@code livingentity} at 49..60 and the float {@code f} at 83..109. Curios writes
 * {@code @ModifyVariable(method=["run"], at=@At(value="INVOKE_ASSIGN",
 * target="Lnet/minecraft/world/item/enchantment/EnchantmentHelper;getEnchantmentLevel(Lnet/minecraft/core/Holder;Lnet/minecraft/world/entity/LivingEntity;)I",
 * ordinal=0), index=5)}, so Mixin finds no int store to slot 5 at that call and skips the optional injection
 * ({@code original minimum=0; optional injection skipped}) — the looting bonus never runs.
 *
 * <p>The host's {@code run} has exactly one call to that method and its very next instruction is
 * {@code istore 4}, so the handler still receives the same value (the enchantment level), just from the slot the
 * merged class actually writes. {@code -Dforbric.curiosLooting=off} leaves the mixin as written.
 */
public final class CuriosEnchantedCountMixinAdapter {
	/** {@code off} leaves the handler in place. */
	public static final String PROPERTY = "forbric.curiosLooting";

	private static final String MIXIN =
			"top/theillusivec4/curios/mixin/core/MixinEnchantedCountIncreaseFunction";
	private static final String TARGET =
			"net/minecraft/world/level/storage/loot/functions/EnchantedCountIncreaseFunction";
	private static final String HANDLER = "curios$applyEnchantBonus";
	private static final String HANDLER_DESC =
			"(ILnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/storage/loot/LootContext;)I";
	private static final String RUN = "run";
	private static final String RUN_DESC =
			"(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/level/storage/loot/LootContext;)"
			+ "Lnet/minecraft/world/item/ItemStack;";
	private static final String HELPER = "net/minecraft/world/item/enchantment/EnchantmentHelper";
	private static final String GET_LEVEL = "getEnchantmentLevel";
	private static final String GET_LEVEL_DESC =
			"(Lnet/minecraft/core/Holder;Lnet/minecraft/world/entity/LivingEntity;)I";
	private static final String TARGET_SPELLED = "L" + HELPER + ";" + GET_LEVEL + GET_LEVEL_DESC;
	private static final String MODIFY_VARIABLE =
			"Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
	private static final int OLD_INDEX = 5;
	private static final int NEW_INDEX = 4;

	private CuriosEnchantedCountMixinAdapter() {
	}

	/** @return 1 when the index was moved, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name) || mixin.methods == null) return 0;
		if (!MixinFit.mixinTargets(mixin).contains(TARGET)) return 0;
		ClassNode host = targets.apply(TARGET);
		if (host == null || host.methods == null) return 0;

		// Proof on the host: run(...) has exactly one getEnchantmentLevel call and the next real instruction is
		// `istore 4`.
		MethodNode run = null;
		for (MethodNode m : host.methods) {
			if (RUN.equals(m.name) && RUN_DESC.equals(m.desc)) {
				run = m;
				break;
			}
		}
		if (run == null || run.instructions == null) return 0;
		int calls = 0;
		int storeSlot = -1;
		for (AbstractInsnNode insn : run.instructions) {
			if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
					&& HELPER.equals(call.owner) && GET_LEVEL.equals(call.name) && GET_LEVEL_DESC.equals(call.desc)) {
				calls++;
				AbstractInsnNode next = nextOpcode(call);
				if (next instanceof VarInsnNode store && store.getOpcode() == Opcodes.ISTORE) {
					storeSlot = store.var;
				}
			}
		}
		if (calls != 1 || storeSlot != NEW_INDEX) return 0;

		// Proof on the mixin: the one @ModifyVariable asks for index=5 on an INVOKE_ASSIGN of that call (ordinal 0).
		MethodNode handler = null;
		for (MethodNode m : mixin.methods) {
			if (HANDLER.equals(m.name) && HANDLER_DESC.equals(m.desc)) {
				handler = m;
				break;
			}
		}
		if (handler == null) return 0;
		AnnotationNode modify = null;
		int count = 0;
		for (List<AnnotationNode> list : List.of(nullToEmpty(handler.visibleAnnotations),
				nullToEmpty(handler.invisibleAnnotations))) {
			for (AnnotationNode a : list) {
				if (MODIFY_VARIABLE.equals(a.desc)) {
					modify = a;
					count++;
				}
			}
		}
		if (count != 1 || modify == null) return 0;
		if (!selectsRun(MixinFit.stringList(MixinFit.value(modify, "method")))) return 0;
		if (!(MixinFit.value(modify, "index") instanceof Integer index) || index != OLD_INDEX) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(modify);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.getFirst();
		if (!"INVOKE_ASSIGN".equals(String.valueOf(MixinFit.value(at, "value")))) return 0;
		if (MixinFit.value(at, "ordinal") != null) {
			Object ordinal = MixinFit.value(at, "ordinal");
			if (!(ordinal instanceof Integer o) || o != 0) return 0;
		}
		Object target = MixinFit.value(at, "target");
		String spelled = target instanceof String s ? s : null;
		String answered = MixinCapturedLocalsShim.refmapAnswer(mixin.name, TARGET_SPELLED);
		if (!TARGET_SPELLED.equals(spelled) && !TARGET_SPELLED.equals(answered)) return 0;

		boolean replaced = false;
		if (modify.values != null) {
			for (int i = 0; i + 1 < modify.values.size(); i += 2) {
				if ("index".equals(modify.values.get(i)) && Integer.valueOf(OLD_INDEX).equals(modify.values.get(i + 1))) {
					modify.values.set(i + 1, NEW_INDEX);
					replaced = true;
				}
			}
		}
		if (!replaced) return 0;

		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.') + ": " + HANDLER
				+ " @ModifyVariable index moved from " + OLD_INDEX + " to " + NEW_INDEX
				+ " - merged EnchantedCountIncreaseFunction.run stores the getEnchantmentLevel result in local "
				+ NEW_INDEX + " (slot " + OLD_INDEX + " is the LivingEntity/float in this base)");
		return 1;
	}

	private static boolean selectsRun(List<String> selectors) {
		for (String selector : selectors) {
			if (RUN.equals(selector) || ("run" + RUN_DESC).equals(selector)) return true;
		}
		return false;
	}

	private static List<AnnotationNode> nullToEmpty(List<AnnotationNode> list) {
		return list == null ? List.of() : list;
	}

	private static AbstractInsnNode nextOpcode(AbstractInsnNode node) {
		AbstractInsnNode next = node.getNext();
		while (next != null && next.getOpcode() < 0) next = next.getNext();
		return next;
	}
}
