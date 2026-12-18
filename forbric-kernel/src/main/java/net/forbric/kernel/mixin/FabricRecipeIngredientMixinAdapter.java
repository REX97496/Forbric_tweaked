/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Drops fabric-recipe-api-v1's dead {@code IngredientMixin.useCustomIngredientPacketCodec} on the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}): vanilla 1.21.1 built {@code Ingredient.
 * CONTENTS_STREAM_CODEC} as {@code getCodec(false).xmap(...)}, and fabric-recipe-api-v1's mixin wraps that
 * {@code xmap} expression with {@code @ModifyExpressionValue} to substitute its {@code
 * CustomIngredientPacketCodec}. NeoForge replaced the expression with an anonymous {@code new Ingredient$1()}
 * ({@code Ingredient.<clinit>} offset 13 {@code new}, 17 {@code invokespecial <init>}, 20 {@code putstatic
 * CONTENTS_STREAM_CODEC}), so the {@code PacketCodec.xmap} anchor resolves nowhere and the handler never attaches:
 *
 * <ul>
 *   <li>Mixin reports {@code IngredientMixin useCustomIngredientPacketCodec ... did not attach (final handler
 *       references=0); original minimum=1; required injection unavailable}.</li>
 *   <li>Fit line: {@code @At(INVOKE) net.minecraft.network.codec.PacketCodec.xmap in Ingredient.<clinit>}.</li>
 * </ul>
 *
 * <p>The replacement is not a handler move: {@code FabricIngredientCodecTransformer} inserts a
 * {@code KernelFabricIngredients.wrap(StreamCodec)StreamCodec} call in front of that same {@code putstatic}, and
 * the kernel codec writes Fabric's custom ingredient under its own marker ({@code -2}, distinct from NeoForge's
 * {@code -1}) before delegating everything else to {@code Ingredient$1}. The dead handler method is removed so
 * Mixin does not keep trying to resolve a {@code PacketCodec.xmap} call that no longer exists. The other handler
 * ({@code injectCodec}) keeps its own anchor and still attaches.
 *
 * <p>{@code -Dforbric.fabricRecipeIngredient=off} leaves the mixin as fabric-api wrote it.
 */
public final class FabricRecipeIngredientMixinAdapter {
	/** {@code off} leaves the handler in place. */
	public static final String PROPERTY = "forbric.fabricRecipeIngredient";

	private static final String MIXIN = "net/fabricmc/fabric/mixin/recipe/ingredient/IngredientMixin";
	private static final String TARGET = "net/minecraft/world/item/crafting/Ingredient";
	private static final String HANDLER = "useCustomIngredientPacketCodec";
	private static final String HANDLER_DESC =
			"(Lnet/minecraft/network/codec/StreamCodec;)Lnet/minecraft/network/codec/StreamCodec;";
	private static final String MODIFY_EXPRESSION =
			"Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
	private static final String YARN_XMAP = "Lnet/minecraft/network/codec/PacketCodec;xmap("
			+ "Ljava/util/function/Function;Ljava/util/function/Function;)"
			+ "Lnet/minecraft/network/codec/PacketCodec;";
	private static final String MOJ_XMAP = "Lnet/minecraft/network/codec/StreamCodec;map("
			+ "Ljava/util/function/Function;Ljava/util/function/Function;)"
			+ "Lnet/minecraft/network/codec/StreamCodec;";
	private static final String CODEC = "Lnet/minecraft/network/codec/StreamCodec;";
	private static final String HELPER = "net/forbric/kernel/runtime/KernelFabricIngredients";
	private static final String WRAP_DESC = "(" + CODEC + ")" + CODEC;
	private static final String INNER = TARGET + "$1";

	private FabricRecipeIngredientMixinAdapter() {
	}

	/** @return 1 when the handler was dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name) || mixin.methods == null) return 0;
		ClassNode host = targets.apply(TARGET);
		if (host == null || host.methods == null) return 0;

		MethodNode clinit = null;
		for (MethodNode m : host.methods) {
			if ("<clinit>".equals(m.name) && "()V".equals(m.desc)) {
				clinit = m;
				break;
			}
		}
		if (clinit == null) return 0;

		// Proof on the host: the xmap call is gone (both spellings), there is one CONTENTS_STREAM_CODEC putstatic,
		// and its value arrives through `new Ingredient$1()` followed by the kernel wrap call.
		int maps = 0;
		int puts = 0;
		FieldInsnNode put = null;
		for (AbstractInsnNode insn : clinit.instructions) {
			if (insn instanceof MethodInsnNode call) {
				String spelled = "L" + call.owner + ";" + call.name + call.desc;
				if (YARN_XMAP.equals(spelled) || MOJ_XMAP.equals(spelled)) maps++;
			}
			if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTSTATIC && TARGET.equals(f.owner)
					&& "CONTENTS_STREAM_CODEC".equals(f.name) && CODEC.equals(f.desc)) {
				put = f;
				puts++;
			}
		}
		if (maps != 0 || puts != 1) return 0;
		AbstractInsnNode wrapCall = previousOpcode(put);
		if (!(wrapCall instanceof MethodInsnNode wrap) || wrap.getOpcode() != Opcodes.INVOKESTATIC
				|| !HELPER.equals(wrap.owner) || !"wrap".equals(wrap.name) || !WRAP_DESC.equals(wrap.desc)) {
			return 0;
		}
		AbstractInsnNode ctorCall = previousOpcode(wrapCall);
		if (!(ctorCall instanceof MethodInsnNode ctor) || ctor.getOpcode() != Opcodes.INVOKESPECIAL
				|| !INNER.equals(ctor.owner) || !"<init>".equals(ctor.name) || !"()V".equals(ctor.desc)) {
			return 0;
		}

		// Proof on the mixin: the handler is the @ModifyExpressionValue on <clinit> xmap and nothing else calls it.
		MethodNode handler = null;
		for (MethodNode m : mixin.methods) {
			if (HANDLER.equals(m.name) && HANDLER_DESC.equals(m.desc)) {
				handler = m;
				break;
			}
		}
		if (handler == null) return 0;
		AnnotationNode modify = null;
		int modifies = 0;
		if (handler.visibleAnnotations != null) {
			for (AnnotationNode a : handler.visibleAnnotations) {
				if (MODIFY_EXPRESSION.equals(a.desc)) {
					modify = a;
					modifies++;
				}
			}
		}
		if (handler.invisibleAnnotations != null) {
			for (AnnotationNode a : handler.invisibleAnnotations) if (MODIFY_EXPRESSION.equals(a.desc)) modifies++;
		}
		if (modifies != 1 || modify == null) return 0;
		if (!MixinFit.stringList(MixinFit.value(modify, "method")).equals(List.of("<clinit>"))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(modify);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.getFirst();
		if (!"INVOKE".equals(String.valueOf(MixinFit.value(at, "value")))) return 0;
		if (MixinFit.value(at, "ordinal") != null) return 0;
		Object target = MixinFit.value(at, "target");
		String spelled = target instanceof String s ? s : null;
		String answered = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_XMAP);
		boolean targetOk = YARN_XMAP.equals(spelled) || MOJ_XMAP.equals(spelled)
				|| (spelled != null && spelled.equals(answered));
		if (!targetOk) return 0;

		for (MethodNode m : mixin.methods) {
			if (m == handler || m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call && HANDLER.equals(call.name)
						&& HANDLER_DESC.equals(call.desc)) {
					return 0;
				}
			}
		}

		mixin.methods.remove(handler);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": useCustomIngredientPacketCodec dropped - NeoForge replaced the getCodec(false).xmap call in "
				+ "Ingredient.<clinit> with an anonymous new Ingredient$1(), so the PacketCodec.xmap anchor resolves "
				+ "nowhere; FabricIngredientCodecTransformer already wraps that codec through "
				+ "KernelFabricIngredients.wrap(...) for the custom-ingredient wire form");
		return 1;
	}

	private static AbstractInsnNode previousOpcode(AbstractInsnNode node) {
		AbstractInsnNode prev = node.getPrevious();
		while (prev != null && prev.getOpcode() < 0) prev = prev.getPrevious();
		return prev;
	}
}
