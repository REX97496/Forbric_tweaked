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
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Keeps fabric-item-api-v1's four enchanting redirects alive on the merged base, where NeoForge moved the
 * "can this enchantment go on this stack" check from {@code Enchantment.canEnchant(ItemStack)} /
 * {@code Enchantment.isPrimaryItem(ItemStack)} onto the stack: {@code ItemStack.supportsEnchantment(Holder)} and
 * {@code ItemStack.canApplyAtEnchantingTable(Enchantment)}.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) and against the remapped guest jar: the mixin handlers
 * carry the Yarn spellings ({@code AnvilScreenHandlerMixin.callAllowEnchantingEvent} redirects
 * {@code Enchantment.isAcceptableItem(ItemStack)Z} in {@code AnvilMenu.createResult()V}, the command and loot-function
 * variants the same call in {@code EnchantCommand.enchant} and {@code EnchantRandomlyFunction.lambda$run$4}, and
 * {@code EnchantmentHelperMixin.useCustomEnchantingChecks} redirects {@code Enchantment.isPrimaryItem(ItemStack)Z}
 * in {@code EnchantmentHelper.lambda$getAvailableEnchantmentResults$41(ItemStack,Z,Holder)Z}). The refmap maps
 * {@code isAcceptableItem} to {@code canEnchant}, but the merged base never calls {@code canEnchant} in any of those
 * hosts — each makes exactly one call of the NeoForge stack-side check instead. So all four handlers are skipped as
 * "did not attach" and every {@code EnchantmentEvents.ALLOW_ENCHANTING} listener fabric-item-api-v1 fans out to is
 * never asked.
 *
 * <p>Each handler is rewritten as a wrapper: the handler keeps its body (the {@code ItemStack.canBeEnchantedWith}
 * call it was written for), an outer method with the signature Mixin expects for the merged call takes the moved
 * annotation and forwards to it. The wrapper only fires when the target host method exists and makes exactly one
 * call of the merged check. {@code -Dforbric.fabricItemApi=off} leaves the mixins as written.
 */
public final class FabricItemApiMixinAdapter {
	/** {@code off} leaves the anchors as written. */
	public static final String PROPERTY = "forbric.fabricItemApi";

	private static final String SUFFIX = "$forbricitem";
	private static final String ENCHANTMENT = "Lnet/minecraft/world/item/enchantment/Enchantment;";
	private static final String ITEM_STACK = "Lnet/minecraft/world/item/ItemStack;";
	private static final String HOLDER = "Lnet/minecraft/core/Holder;";
	private static final String SUPPORTS = "Lnet/minecraft/world/item/ItemStack;supportsEnchantment(Lnet/minecraft/core/Holder;)Z";
	private static final String CAN_APPLY =
			"Lnet/minecraft/world/item/ItemStack;canApplyAtEnchantingTable(Lnet/minecraft/world/item/enchantment/Enchantment;)Z";
	private static final String YARN_ACCEPTABLE =
			"Lnet/minecraft/enchantment/Enchantment;isAcceptableItem(Lnet/minecraft/item/ItemStack;)Z";
	private static final String YARN_PRIMARY = "Lnet/minecraft/enchantment/Enchantment;isPrimaryItem(Lnet/minecraft/item/ItemStack;)Z";

	private record Row(String mixin, String handler, String oldDesc, String hostSelector, String oldYarn,
			String newTarget, String newDesc, int[] forward) {
	}

	private static final Row[] ROWS = {
			// AnvilScreenHandlerMixin.callAllowEnchantingEvent(Enchantment, ItemStack, Holder)Z (instance)
			//   -> (ItemStack receiver, Holder arg)Z
			new Row("net/fabricmc/fabric/mixin/item/AnvilScreenHandlerMixin", "callAllowEnchantingEvent",
					"(" + ENCHANTMENT + ITEM_STACK + HOLDER + ")Z",
					"createResult()V", YARN_ACCEPTABLE, SUPPORTS,
					"(" + ITEM_STACK + HOLDER + ")Z", new int[] {-1, 0, 1}),
			// EnchantCommandMixin.callAllowEnchantingEvent(Enchantment, ItemStack, CommandSourceStack, Collection, Holder)Z
			//   -> (ItemStack receiver, Holder arg, CommandSourceStack, Collection, Holder, int)Z
			new Row("net/fabricmc/fabric/mixin/item/EnchantCommandMixin", "callAllowEnchantingEvent",
					"(" + ENCHANTMENT + ITEM_STACK
							+ "Lnet/minecraft/commands/CommandSourceStack;Ljava/util/Collection;" + HOLDER + ")Z",
					"enchant(Lnet/minecraft/commands/CommandSourceStack;Ljava/util/Collection;Lnet/minecraft/core/Holder;I)I",
					YARN_ACCEPTABLE, SUPPORTS,
					"(" + ITEM_STACK + HOLDER + "Lnet/minecraft/commands/CommandSourceStack;Ljava/util/Collection;"
							+ HOLDER + "I)Z",
					new int[] {-1, 0, 2, 3, 1}),
			// EnchantRandomlyLootFunctionMixin.callAllowEnchantingEvent(Enchantment, ItemStack, boolean, ItemStack, Holder)Z
			//   -> (ItemStack receiver, Holder arg, boolean, ItemStack, Holder)Z
			new Row("net/fabricmc/fabric/mixin/item/EnchantRandomlyLootFunctionMixin", "callAllowEnchantingEvent",
					"(" + ENCHANTMENT + ITEM_STACK + "Z" + ITEM_STACK + HOLDER + ")Z",
					"lambda$run$4(Z" + ITEM_STACK + HOLDER + ")Z", YARN_ACCEPTABLE, SUPPORTS,
					"(" + ITEM_STACK + HOLDER + "Z" + ITEM_STACK + HOLDER + ")Z", new int[] {-1, 0, 2, 3, 4}),
			// EnchantmentHelperMixin.useCustomEnchantingChecks(Enchantment, ItemStack, ItemStack, boolean, Holder)Z
			//   -> (ItemStack receiver, Enchantment arg, ItemStack, boolean, Holder)Z
			new Row("net/fabricmc/fabric/mixin/item/EnchantmentHelperMixin", "useCustomEnchantingChecks",
					"(" + ENCHANTMENT + ITEM_STACK + ITEM_STACK + "Z" + HOLDER + ")Z",
					"lambda$getAvailableEnchantmentResults$41(" + ITEM_STACK + "Z" + HOLDER + ")Z", YARN_PRIMARY,
					CAN_APPLY,
					"(" + ITEM_STACK + ENCHANTMENT + ITEM_STACK + "Z" + HOLDER + ")Z", new int[] {1, 0, 2, 3, 4}) };

	private FabricItemApiMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		int moved = 0;
		for (Row row : ROWS) {
			if (!row.mixin().equals(mixin.name)) continue;
			if (adapt(mixin, row, targets)) moved++;
		}
		return moved;
	}

	private static boolean adapt(ClassNode mixin, Row row, Function<String, ClassNode> targets) {
		MethodNode handler = method(mixin, row.handler(), row.oldDesc());
		if (handler == null) return false;
		AnnotationNode redirect = MixinFit.injectorOf(handler);
		if (redirect == null || !redirect.desc.endsWith("/Redirect;")) return false;
		List<String> selectors = MixinFit.stringList(MixinFit.value(redirect, "method"));
		if (selectors.size() != 1) return false;
		String selector = selectors.get(0);
		if (!selector.equals(row.hostSelector()) && !selector.equals(nameOf(row.hostSelector()))) {
			// The remapped jar keeps the intermediary method name where the mixin was written where the handler
			// names a lambda (EnchantmentHelperMixin's is method_60143); the refmap carries the official answer.
			String resolved = MixinCapturedLocalsShim.refmapAnswer(mixin.name, selector);
			if (resolved == null || !resolved.endsWith(";" + row.hostSelector())) return false;
		}
		List<AnnotationNode> ats = MixinFit.atNodes(redirect);
		if (ats.size() != 1) return false;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.value(at, "value"))) return false;
		Object ordinal = MixinFit.value(at, "ordinal");
		if (ordinal != null && !Integer.valueOf(0).equals(ordinal)) return false;
		Object spelled = MixinFit.value(at, "target");
		if (!(spelled instanceof String s)) return false;
		if (!s.equals(row.oldYarn())) {
			String answer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, row.oldYarn());
			if (!s.equals(answer)) return false;
		}
		List<String> targetNames = MixinFit.mixinTargets(mixin);
		if (targetNames.size() != 1) return false;
		ClassNode target = targets.apply(targetNames.get(0));
		if (target == null || target.methods == null) return false;
		MethodNode host = method(target, nameOf(row.hostSelector()), descOf(row.hostSelector()));
		if (host == null) return false;
		// The proof: the merged host makes no call of the vanilla check the mixin redirects, and exactly one call
		// of the stack-side check that took its place.
		if (calls(host, row.oldYarn()) != 0) return false;
		if (calls(host, row.newTarget()) != 1) return false;

		set(at, "target", row.newTarget());
		set(redirect, "method", new ArrayList<>(List.of(row.hostSelector())));

		Type[] outerArgs = Type.getArgumentTypes(row.newDesc());
		Type[] innerArgs = Type.getArgumentTypes(handler.desc);
		if (innerArgs.length != row.forward().length) return false;
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;

		int[] slots = new int[outerArgs.length];
		int next = isStatic ? 0 : 1;
		for (int i = 0; i < outerArgs.length; i++) {
			slots[i] = next;
			next += outerArgs[i].getSize();
		}

		String outerName = handler.name;
		String aside = MixinHandlerShim.asideName(mixin.name, outerName, SUFFIX);
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, outerName, row.newDesc(), null, null);
		outer.visibleAnnotations = new ArrayList<>(List.of(redirect));
		if (handler.visibleAnnotations != null) handler.visibleAnnotations.remove(redirect);
		if (handler.invisibleAnnotations != null) handler.invisibleAnnotations.remove(redirect);

		int stack = 0;
		if (!isStatic) {
			outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			stack += 1;
		}
		for (int i = 0; i < innerArgs.length; i++) {
			int src = row.forward()[i];
			if (src < 0) {
				outer.instructions.add(new InsnNode(Opcodes.ACONST_NULL));
				stack += 1;
			} else {
				Type type = outerArgs[src];
				outer.instructions.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), slots[src]));
				stack += type.getSize();
			}
		}
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, isStatic, aside, handler.desc));
		Type ret = Type.getReturnType(handler.desc);
		outer.instructions.add(new InsnNode(ret.getOpcode(Opcodes.IRETURN)));
		outer.maxStack = Math.max(stack, 1);
		outer.maxLocals = next;

		handler.name = aside;
		mixin.methods.add(outer);
		ForbricLog.info("[Forbric/Mixin] %s.%s: @Redirect %s now redirects %s, the call the merged %s.%s makes instead"
				+ " (the handler is wrapped so its canBeEnchantedWith call still runs)", mixin.name.replace('/', '.'),
				outerName, s, row.newTarget(), target.name.replace('/', '.'), row.hostSelector());
		return true;
	}

	private static String nameOf(String selector) {
		int paren = selector.indexOf('(');
		return paren < 0 ? selector : selector.substring(0, paren);
	}

	private static String descOf(String selector) {
		int paren = selector.indexOf('(');
		return paren < 0 ? "" : selector.substring(paren);
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	/** How many calls of the {@code Lowner;name(desc)ret} selector a method body makes. */
	private static int calls(MethodNode body, String selector) {
		int paren = selector.indexOf('(');
		int semi = selector.lastIndexOf(';', paren);
		if (paren <= 0 || semi <= 0) return 0;
		String owner = selector.substring(1, semi);
		String name = selector.substring(semi + 1, paren);
		String desc = selector.substring(paren);
		int count = 0;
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
