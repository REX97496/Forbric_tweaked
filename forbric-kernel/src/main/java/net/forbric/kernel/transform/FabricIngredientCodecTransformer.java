/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.transform;

import java.util.function.Predicate;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Wraps the merged {@code Ingredient.CONTENTS_STREAM_CODEC} so fabric-recipe-api-v1's custom ingredients survive
 * the wire format NeoForge put in place.
 *
 * <p>Measured on the 1.21.1 merged base ({@code javap -p -c} of {@code Ingredient.<clinit>}): vanilla built the
 * stream codec as {@code getCodec(false).xmap(...)}, which fabric's {@code IngredientMixin.
 * useCustomIngredientPacketCodec} wraps with {@code @ModifyExpressionValue}. NeoForge replaced that expression with
 * {@code new Ingredient$1()} (offset 13 {@code new}, 17 {@code invokespecial <init>}, 20 {@code putstatic
 * CONTENTS_STREAM_CODEC}), so the mixin's {@code PacketCodec.xmap} anchor resolves nowhere and the handler is
 * dropped by {@code FabricRecipeIngredientMixinAdapter}. This transformer inserts {@code invokestatic
 * KernelFabricIngredients.wrap(StreamCodec)StreamCodec} before that {@code putstatic}, giving the merged
 * {@code Ingredient$1} codec Fabric's custom-ingredient wire form under its own marker.
 *
 * <p>{@code -Dforbric.fabricIngredientCodec=off} leaves the class as the merged base built it.
 */
public final class FabricIngredientCodecTransformer implements ClassTransformer {
	/** {@code off} leaves {@code Ingredient.<clinit>} as the merged base built it. */
	public static final String PROPERTY = "forbric.fabricIngredientCodec";
	public static final String INGREDIENT = "net/minecraft/world/item/crafting/Ingredient";
	public static final String API = "net/fabricmc/fabric/api/recipe/v1/ingredient/FabricIngredient";
	public static final String HELPER = "net/forbric/kernel/runtime/KernelFabricIngredients";
	public static final String CODEC = "Lnet/minecraft/network/codec/StreamCodec;";
	public static final String WRAP_DESC = "(" + CODEC + ")" + CODEC;

	private final Predicate<String> present;

	public FabricIngredientCodecTransformer(Predicate<String> present) {
		this.present = present;
	}

	private boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on")) && present.test(API)
				&& present.test(INGREDIENT);
	}

	@Override
	public String name() {
		return "forbric-fabric-ingredient-contracts";
	}

	@Override
	public AnchorSet anchors() {
		if (!enabled()) return AnchorSet.scanned("Fabric recipe API absent or adapter explicitly disabled");
		return AnchorSet.of(new AnchorSet.Anchor(INGREDIENT.replace('/', '.'), AnchorSet.Severity.REQUIRED,
				"Ingredient.CONTENTS_STREAM_CODEC must be wrapped so Fabric custom ingredients reach the wire"));
	}

	@Override
	public byte[] transform(String name, byte[] bytes, TransformContext context) {
		if (bytes == null || !enabled() || !INGREDIENT.replace('/', '.').equals(name)) return bytes;
		ClassNode node = new ClassNode();
		new ClassReader(bytes).accept(node, 0);
		MethodNode clinit = null;
		for (MethodNode m : node.methods) {
			if ("<clinit>".equals(m.name) && "()V".equals(m.desc)) {
				clinit = m;
				break;
			}
		}
		if (clinit == null) return bytes;

		FieldInsnNode put = null;
		int puts = 0;
		for (AbstractInsnNode insn : clinit.instructions) {
			if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTSTATIC && INGREDIENT.equals(f.owner)
					&& "CONTENTS_STREAM_CODEC".equals(f.name) && CODEC.equals(f.desc)) {
				put = f;
				puts++;
			}
		}
		if (puts != 1) return bytes;
		AbstractInsnNode init = previousOpcode(put);
		if (!(init instanceof MethodInsnNode ctor) || ctor.getOpcode() != Opcodes.INVOKESPECIAL
				|| !(INGREDIENT + "$1").equals(ctor.owner) || !"<init>".equals(ctor.name)
				|| !"()V".equals(ctor.desc)) {
			return bytes;
		}

		clinit.instructions.insertBefore(put,
				new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "wrap", WRAP_DESC, false));
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		ForbricLog.info("[Forbric/MergedBaseCompat] Ingredient.CONTENTS_STREAM_CODEC now wraps NeoForge's "
				+ "Ingredient$1 with Fabric's custom-ingredient wire form (the xmap call fabric-recipe-api-v1 "
				+ "anchored on is gone on this base)");
		return writer.toByteArray();
	}

	private static AbstractInsnNode previousOpcode(AbstractInsnNode node) {
		AbstractInsnNode prev = node.getPrevious();
		while (prev != null && prev.getOpcode() < 0) prev = prev.getPrevious();
		return prev;
	}
}
