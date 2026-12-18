/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Keeps fabric-item-api-v1's craft-remainder hooks alive on the merged base, where NeoForge moved the remainder
 * check from the {@code Item} onto the {@code ItemStack}: the vanilla recipe loop and the brewing stand call
 * {@code ItemStack.hasCraftingRemainingItem()} / {@code ItemStack.getCraftingRemainingItem()} where Fabric API
 * redirects {@code Item.hasRecipeRemainder()} / {@code Item.getRecipeRemainder()}.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) and against the remapped guest jar:
 * <ul>
 * <li>{@code Recipe.getRemainingItems} makes one {@code ItemStack.hasCraftingRemainingItem()} call (offset 34), one
 * {@code ItemStack.getCraftingRemainingItem()} call (44) and one {@code NonNullList.set} call (47); no
 * {@code Item.hasCraftingRemainingItem()} / {@code Item.getCraftingRemainingItem()} call remains, so
 * {@code RecipeMixin.hasStackRemainder} and {@code RecipeMixin.replaceGetRecipeRemainder} do not attach.
 * <li>{@code BrewingStandBlockEntity.doBrew} makes one {@code ItemStack.hasCraftingRemainingItem()} call (65), one
 * {@code ItemStack.getCraftingRemainingItem()} call (72) and two {@code ItemStack.shrink} calls (79, 121); no
 * {@code Item.hasCraftingRemainingItem()} call and no {@code NEW ItemStack(ItemConvertible)} remain, so
 * {@code hasStackRecipeRemainder} and {@code createStackRecipeRemainder} do not attach.
 * <li>{@code MultiPlayerGameMode.sameDestroyTarget} calls {@code ItemStack.shouldCauseBlockBreakReset(ItemStack)} at
 * offset 27 and negates it ({@code ifne} at 30); the Fabric client redirect targets the removed
 * {@code ItemStack.areItemsAndComponentsEqual(ItemStack, ItemStack)}.
 * </ul>
 *
 * <p>The adapter rewrites the three redirects that the merged base can carry, drops the handlers whose call no
 * longer exists ({@code replaceGetRecipeRemainder}, {@code createStackRecipeRemainder} and the ThreadLocal capture
 * that only fed them), and wraps the client redirect so its inverted boolean matches the merged call's sense.
 * {@code -Dforbric.fabricItemRemainder=off} leaves the mixins as written.
 */
public final class FabricItemRemainderMixinAdapter {
	/** {@code off} leaves the anchors as written. */
	public static final String PROPERTY = "forbric.fabricItemRemainder";

	private static final String SUFFIX = "$forbricrem";
	private static final String MIXIN_RECIPE = "net/fabricmc/fabric/mixin/item/RecipeMixin";
	private static final String MIXIN_BREW = "net/fabricmc/fabric/mixin/item/BrewingStandBlockEntityMixin";
	private static final String MIXIN_CLIENT = "net/fabricmc/fabric/mixin/item/client/ClientPlayerInteractionManagerMixin";

	private static final String ITEM = "Lnet/minecraft/world/item/Item;";
	private static final String ITEM_STACK = "Lnet/minecraft/world/item/ItemStack;";
	private static final String OLD_HAS_REMAINDER = "Lnet/minecraft/item/Item;hasRecipeRemainder()Z";
	private static final String OLD_GET_REMAINDER = "Lnet/minecraft/item/Item;getRecipeRemainder()Lnet/minecraft/item/Item;";
	private static final String NEW_HAS_REMAINDER = "Lnet/minecraft/world/item/ItemStack;hasCraftingRemainingItem()Z";
	private static final String STACK_GET_REMAINDER =
			"Lnet/minecraft/world/item/ItemStack;getCraftingRemainingItem()Lnet/minecraft/world/item/ItemStack;";
	private static final String ITEM_HAS_REMAINDER = "Lnet/minecraft/world/item/Item;hasCraftingRemainingItem()Z";
	private static final String ITEM_GET_REMAINDER = "Lnet/minecraft/world/item/Item;getCraftingRemainingItem()Lnet/minecraft/world/item/Item;";
	private static final String STACK_SHRINK = "Lnet/minecraft/world/item/ItemStack;shrink(I)V";
	private static final String NONNULL_SET = "Lnet/minecraft/core/NonNullList;set(ILjava/lang/Object;)Ljava/lang/Object;";
	private static final String YARN_ARE_EQUAL =
			"Lnet/minecraft/item/ItemStack;areItemsAndComponentsEqual(Lnet/minecraft/item/ItemStack;Lnet/minecraft/item/ItemStack;)Z";
	private static final String MOJ_ARE_EQUAL =
			"Lnet/minecraft/world/item/ItemStack;isSameItemSameComponents(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemStack;)Z";
	private static final String RESET_TARGET =
			"Lnet/minecraft/world/item/ItemStack;shouldCauseBlockBreakReset(Lnet/minecraft/world/item/ItemStack;)Z";
	private static final String YARN_DECREMENT = "Lnet/minecraft/item/ItemStack;decrement(I)V";

	private static final String RECIPE_HOST_CLASS = "net/minecraft/world/item/crafting/Recipe";
	private static final String RECIPE_HOST =
			"getRemainingItems(Lnet/minecraft/world/item/crafting/RecipeInput;)Lnet/minecraft/core/NonNullList;";
	private static final String BREW_HOST_CLASS = "net/minecraft/world/level/block/entity/BrewingStandBlockEntity";
	private static final String BREW_HOST =
			"doBrew(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/NonNullList;)V";
	private static final String CLIENT_HOST_CLASS = "net/minecraft/client/multiplayer/MultiPlayerGameMode";
	private static final String CLIENT_HOST = "sameDestroyTarget(Lnet/minecraft/core/BlockPos;)Z";

	private FabricItemRemainderMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		return switch (mixin.name) {
			case MIXIN_RECIPE -> adaptRecipe(mixin, targets);
			case MIXIN_BREW -> adaptBrewingStand(mixin, targets);
			case MIXIN_CLIENT -> adaptClient(mixin, targets);
			default -> 0;
		};
	}

	private static int adaptRecipe(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode target = targets.apply(RECIPE_HOST_CLASS);
		if (target == null || target.methods == null) return 0;
		MethodNode host = method(target, nameOf(RECIPE_HOST), descOf(RECIPE_HOST));
		if (host == null) return 0;
		// The proof: the merged loop checks the remainder on the stack itself, never on the Item, and is the only
		// place these handlers were written for.
		if (calls(host, ITEM_HAS_REMAINDER) != 0 || calls(host, ITEM_GET_REMAINDER) != 0
				|| calls(host, NEW_HAS_REMAINDER) != 1 || calls(host, STACK_GET_REMAINDER) != 1
				|| calls(host, NONNULL_SET) != 1) {
			return 0;
		}
		int moved = 0;

		MethodNode has = method(mixin, "hasStackRemainder", "(" + ITEM + ")Z");
		if (has != null) {
			AnnotationNode redirect = MixinFit.injectorOf(has);
			AnnotationNode at = redirectAt(mixin, redirect, RECIPE_HOST);
			if (at != null && spelled(mixin, MixinFit.value(at, "target"), OLD_HAS_REMAINDER)) {
				set(at, "target", NEW_HAS_REMAINDER);
				has.desc = "(" + ITEM_STACK + ")Z";
				has.localVariables = null;
				ForbricLog.info("[Forbric/Mixin] %s.hasStackRemainder: @Redirect %s now redirects %s, the call the merged"
						+ " %s.%s makes instead", mixin.name.replace('/', '.'), OLD_HAS_REMAINDER, NEW_HAS_REMAINDER,
						target.name.replace('/', '.'), RECIPE_HOST);
				moved++;
			}
		}

		MethodNode gone = method(mixin, "replaceGetRecipeRemainder", "(" + ITEM + ")" + ITEM);
		if (gone != null) {
			AnnotationNode redirect = MixinFit.injectorOf(gone);
			AnnotationNode at = redirectAt(mixin, redirect, RECIPE_HOST);
			if (at != null && spelled(mixin, MixinFit.value(at, "target"), OLD_GET_REMAINDER)
					&& !calledInside(mixin, gone.name, gone.desc)) {
				mixin.methods.remove(gone);
				ForbricLog.info("[Forbric/Mixin] %s.replaceGetRecipeRemainder: dropped - the merged %s.%s has no"
						+ " Item.getRecipeRemainder call to redirect (it passes ItemStack.getCraftingRemainingItem"
						+ " into set, which getStackRemainder already redirects)", mixin.name.replace('/', '.'),
						target.name.replace('/', '.'), RECIPE_HOST);
				moved++;
			}
		}
		return moved;
	}

	private static int adaptBrewingStand(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode target = targets.apply(BREW_HOST_CLASS);
		if (target == null || target.methods == null) return 0;
		MethodNode host = method(target, nameOf(BREW_HOST), descOf(BREW_HOST));
		if (host == null) return 0;
		if (calls(host, ITEM_HAS_REMAINDER) != 0 || calls(host, STACK_GET_REMAINDER) != 1
				|| calls(host, NEW_HAS_REMAINDER) != 1 || calls(host, STACK_SHRINK) != 2
				|| countNew(host, ITEM_STACK) != 0) {
			return 0;
		}
		int moved = 0;

		MethodNode has = method(mixin, "hasStackRecipeRemainder", "(" + ITEM + ")Z");
		if (has != null) {
			AnnotationNode redirect = MixinFit.injectorOf(has);
			AnnotationNode at = redirectAt(mixin, redirect, BREW_HOST);
			if (at != null && spelled(mixin, MixinFit.value(at, "target"), OLD_HAS_REMAINDER)
					&& (has.access & Opcodes.ACC_STATIC) != 0 && (has.access & Opcodes.ACC_PRIVATE) != 0) {
				set(at, "target", NEW_HAS_REMAINDER);
				has.desc = "(" + ITEM_STACK + ")Z";
				// The ThreadLocal the Fabric handler read is only filled after the shrink that follows this check,
				// so read the merged call's own receiver instead: !itemStack.getCraftingRemainingItem().isEmpty().
				has.instructions.clear();
				has.tryCatchBlocks.clear();
				has.localVariables = null;
				LabelNode empty = new LabelNode();
				has.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
				has.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/item/ItemStack",
						"getCraftingRemainingItem", "()Lnet/minecraft/world/item/ItemStack;", false));
				has.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/item/ItemStack",
						"isEmpty", "()Z", false));
				has.instructions.add(new JumpInsnNode(Opcodes.IFEQ, empty));
				has.instructions.add(new InsnNode(Opcodes.ICONST_1));
				has.instructions.add(new InsnNode(Opcodes.IRETURN));
				has.instructions.add(empty);
				has.instructions.add(new InsnNode(Opcodes.ICONST_0));
				has.instructions.add(new InsnNode(Opcodes.IRETURN));
				has.maxStack = 1;
				has.maxLocals = 1;
				ForbricLog.info("[Forbric/Mixin] %s.hasStackRecipeRemainder: @Redirect %s now redirects %s and asks"
						+ " the receiver's getCraftingRemainingItem() (the merged %s.%s reads no ThreadLocal)",
						mixin.name.replace('/', '.'), OLD_HAS_REMAINDER, NEW_HAS_REMAINDER,
						target.name.replace('/', '.'), BREW_HOST);
				moved++;
			}
		}

		MethodNode create = method(mixin, "createStackRecipeRemainder", "("
				+ "Lnet/minecraft/world/level/ItemLike;"
				+ "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)Lnet/minecraft/world/item/ItemStack;");
		if (create != null) {
			AnnotationNode wrap = MixinFit.injectorOf(create);
			if (wrap != null && wrap.desc.endsWith("/WrapOperation;")
					&& MixinFit.stringList(MixinFit.value(wrap, "method")).contains(BREW_HOST)
					&& !calledInside(mixin, create.name, create.desc)) {
				mixin.methods.remove(create);
				ForbricLog.info("[Forbric/Mixin] %s.createStackRecipeRemainder: dropped - the merged %s.%s constructs"
						+ " no ItemStack(ItemConvertible) for this @WrapOperation to wrap (it uses"
						+ " ItemStack.getCraftingRemainingItem directly)", mixin.name.replace('/', '.'),
						target.name.replace('/', '.'), BREW_HOST);
				moved++;
			}
		}

		MethodNode capture = method(mixin, "captureItemStack", "(Lnet/minecraft/world/level/Level;"
				+ "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/NonNullList;"
				+ "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;" + ITEM_STACK + ")V");
		if (capture != null) {
			AnnotationNode inject = MixinFit.injectorOf(capture);
			List<AnnotationNode> ats = inject == null ? List.of() : MixinFit.atNodes(inject);
			boolean fedOnly = ats.size() == 1 && "INVOKE".equals(MixinFit.value(ats.get(0), "value"))
					&& spelled(mixin, MixinFit.value(ats.get(0), "target"), YARN_DECREMENT);
			if (fedOnly && !calledInside(mixin, capture.name, capture.desc)) {
				mixin.methods.remove(capture);
				ForbricLog.info("[Forbric/Mixin] %s.captureItemStack: dropped - it only filled the ThreadLocal the"
						+ " rewritten hasStackRecipeRemainder no longer reads and the dropped createStackRecipeRemainder"
						+ " consumed", mixin.name.replace('/', '.'));
				moved++;
			}
		}
		return moved;
	}

	private static int adaptClient(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode target = targets.apply(CLIENT_HOST_CLASS);
		if (target == null || target.methods == null) return 0;
		MethodNode host = method(target, "sameDestroyTarget", "(Lnet/minecraft/core/BlockPos;)Z");
		if (host == null) return 0;
		if (calls(host, YARN_ARE_EQUAL) != 0 || calls(host, MOJ_ARE_EQUAL) != 0 || calls(host, RESET_TARGET) != 1) {
			return 0;
		}
		// The merged call's boolean means "reset the break" and the host negates it (ifne right after the call),
		// while the Fabric handler returns "unchanged" - the wrapper inverts it.
		MethodInsnNode call = callNode(host, RESET_TARGET);
		if (call == null || nextReal(call) == null || nextReal(call).getOpcode() != Opcodes.IFNE) return 0;

		MethodNode handler = method(mixin, "fabricItemContinueBlockBreakingInject", "(" + ITEM_STACK + ITEM_STACK + ")Z");
		if (handler == null) return 0;
		AnnotationNode redirect = MixinFit.injectorOf(handler);
		AnnotationNode at = redirectAt(mixin, redirect, CLIENT_HOST);
		if (at == null || !spelled(mixin, MixinFit.value(at, "target"), YARN_ARE_EQUAL)) return 0;
		if ((handler.access & Opcodes.ACC_STATIC) != 0) return 0;

		set(at, "target", RESET_TARGET);
		set(redirect, "method", new ArrayList<>(List.of(CLIENT_HOST)));

		String outerName = handler.name;
		String aside = MixinHandlerShim.asideName(mixin.name, outerName, SUFFIX);
		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, outerName, handler.desc, null, null);
		outer.visibleAnnotations = new ArrayList<>(List.of(redirect));
		if (handler.visibleAnnotations != null) handler.visibleAnnotations.remove(redirect);
		if (handler.invisibleAnnotations != null) handler.invisibleAnnotations.remove(redirect);

		Type[] args = Type.getArgumentTypes(handler.desc);
		int slot = 1;
		int stack = 0;
		outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
		stack = 1;
		for (Type type : args) {
			outer.instructions.add(new VarInsnNode(type.getOpcode(Opcodes.ILOAD), slot));
			slot += type.getSize();
			stack += type.getSize();
		}
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, false, aside, handler.desc));
		LabelNode unchanged = new LabelNode();
		outer.instructions.add(new JumpInsnNode(Opcodes.IFEQ, unchanged));
		outer.instructions.add(new InsnNode(Opcodes.ICONST_1));
		outer.instructions.add(new InsnNode(Opcodes.IRETURN));
		outer.instructions.add(unchanged);
		outer.instructions.add(new InsnNode(Opcodes.ICONST_0));
		outer.instructions.add(new InsnNode(Opcodes.IRETURN));
		outer.maxStack = Math.max(stack, 1);
		outer.maxLocals = slot;

		handler.name = aside;
		mixin.methods.add(outer);
		ForbricLog.info("[Forbric/Mixin] %s.%s: @Redirect %s now redirects %s and inverts it (the merged %s.%s negates"
				+ " the call: shouldCauseBlockBreakReset means reset, the Fabric handler returns unchanged)",
				mixin.name.replace('/', '.'), outerName, YARN_ARE_EQUAL, RESET_TARGET, target.name.replace('/', '.'),
				CLIENT_HOST);
		return 1;
	}

	/**
	 * The single {@code @At} of a redirect whose enclosing injector names exactly {@code hostSelector} in its
	 * {@code method} list and is not gated on an ordinal or slice.
	 */
	private static AnnotationNode redirectAt(ClassNode mixin, AnnotationNode injector, String hostSelector) {
		if (injector == null || !injector.desc.endsWith("/Redirect;")) return null;
		List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
		if (selectors.size() != 1) return null;
		String selector = selectors.get(0);
		if (!selector.equals(hostSelector) && !selector.equals(nameOf(hostSelector))) {
			String resolved = MixinCapturedLocalsShim.refmapAnswer(mixin.name, selector);
			if (resolved == null || !resolved.endsWith(";" + hostSelector)) return null;
		}
		if (MixinFit.value(injector, "slice") != null) return null;
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return null;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.value(at, "value"))) return null;
		Object ordinal = MixinFit.value(at, "ordinal");
		if (ordinal != null && !Integer.valueOf(0).equals(ordinal)) return null;
		Object shift = MixinFit.value(at, "shift");
		if (shift != null && !"BEFORE".equals(String.valueOf(shift))) return null;
		return at;
	}

	/** Whether the spelled target is the Yarn one or the official one the guest jar's own refmap answers for it. */
	private static boolean spelled(ClassNode mixin, Object value, String yarn) {
		if (!(value instanceof String s)) return false;
		if (s.equals(yarn)) return true;
		String answer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, yarn);
		return s.equals(answer);
	}

	private static boolean calledInside(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			for (AbstractInsnNode insn : method.instructions.toArray()) {
				if (insn instanceof MethodInsnNode call && call.name.equals(name) && call.desc.equals(desc)) return true;
			}
		}
		return false;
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

	private static MethodInsnNode callNode(MethodNode body, String selector) {
		int paren = selector.indexOf('(');
		int semi = selector.lastIndexOf(';', paren);
		if (paren <= 0 || semi <= 0) return null;
		String owner = selector.substring(1, semi);
		String name = selector.substring(semi + 1, paren);
		String desc = selector.substring(paren);
		for (AbstractInsnNode insn : body.instructions.toArray()) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
					&& call.desc.equals(desc)) {
				return call;
			}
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

	private static int countNew(MethodNode body, String internalName) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions.toArray()) {
			if (insn instanceof TypeInsnNode node && node.getOpcode() == Opcodes.NEW && node.desc.equals(internalName)) {
				count++;
			}
		}
		return count;
	}

	private static AbstractInsnNode nextReal(AbstractInsnNode insn) {
		for (AbstractInsnNode next = insn.getNext(); next != null; next = next.getNext()) {
			if (next instanceof LabelNode || next instanceof org.objectweb.asm.tree.FrameNode
					|| next instanceof org.objectweb.asm.tree.LineNumberNode) {
				continue;
			}
			return next;
		}
		return null;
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
