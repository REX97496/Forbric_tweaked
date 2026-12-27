/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Drops five stale Fabric Rendering Fluids handlers on the merged 1.21.1 base.
 *
 * <p>The remapped guest jar's {@code FluidRendererMixin} carries eight handlers for
 * {@code LiquidBlockRenderer.tesselate}. Three still bind on the merged base:
 * {@code onHeadRender} (HEAD, cancellable), {@code onResourceReloadReturn} (RETURN of
 * {@code setupSprites()}) and {@code modTintColor} (the int {@code chk} constant 16 before the
 * vertex loop). The other five target call shapes the merged base no longer has (measured with
 * {@code javap -p -c}): {@code tesselate} neither calls {@code isNeighborSameFluid(FluidState,
 * FluidState)} nor {@code BlockState.getBlock()}, and never reads the {@code waterOverlay} field.
 * Their anchors (a ModifyVariable on {@code isSameFluid}, a Redirect on the
 * {@code waterOverlaySprite} field and a Redirect/ModifyVariable on {@code BlockState.getBlock})
 * therefore cannot resolve, leaving fabric-rendering-fluids-v1 partially applied. The merged
 * base's {@code tesselate} shim already supplies Fabric sprites and tint through
 * {@code KernelFabricFluids}, so these five handlers are dead as well as unattachable and are
 * removed here; the three working handlers stay untouched.
 *
 * <p>The drop is guarded by the merged host: {@code tesselate} must still lack all five
 * anchor shapes, the three retained handlers must still be present with their annotations, and
 * each of the five must be the measured handler with its annotation targeting the old
 * Yarn/official call. Any deviation, and {@code -Dforbric.fabricRenderingFluids=off}, leaves
 * the mixin as fabric-api wrote it.
 */
public final class FabricRenderingFluidsMixinAdapter {
	/** {@code off} leaves the handlers in place. */
	public static final String PROPERTY = "forbric.fabricRenderingFluids";

	static final String MIXIN = "net/fabricmc/fabric/mixin/client/rendering/fluid/FluidRendererMixin";
	static final String HOST = "net/minecraft/client/renderer/block/LiquidBlockRenderer";
	static final String SPRITE = "Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;";
	static final String SPRITE_ARRAY = "[" + SPRITE;
	static final String TESSELATE_DESC =
			"(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
			+ "Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/level/block/state/BlockState;"
			+ "Lnet/minecraft/world/level/material/FluidState;)V";
	static final String FLUID_PAIR = "(Lnet/minecraft/world/level/material/FluidState;"
			+ "Lnet/minecraft/world/level/material/FluidState;)Z";
	static final String GET_BLOCK = "()Lnet/minecraft/world/level/block/Block;";
	static final String BLOCK_STATE = "net/minecraft/world/level/block/state/BlockState";

	/** Annotation descriptors as Mixin reads them after the guest remap. */
	static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
	static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";

	static final Set<String> FLUID_SAME_TARGETS = Set.of(
			"Lnet/minecraft/client/render/block/FluidRenderer;isSameFluid("
					+ "Lnet/minecraft/fluid/FluidState;Lnet/minecraft/fluid/FluidState;)Z",
			"L" + HOST + ";isNeighborSameFluid" + FLUID_PAIR,
			"L" + HOST + ";isSameFluid" + FLUID_PAIR);
	static final Set<String> OVERLAY_FIELD_TARGETS = Set.of(
			"Lnet/minecraft/client/render/block/FluidRenderer;waterOverlaySprite:"
					+ "Lnet/minecraft/client/texture/Sprite;",
			"L" + HOST + ";waterOverlay:" + SPRITE);
	static final Set<String> GET_BLOCK_TARGETS = Set.of(
			"Lnet/minecraft/block/BlockState;getBlock()Lnet/minecraft/block/Block;",
			"L" + BLOCK_STATE + ";getBlock" + GET_BLOCK);
	static final String KEPT_RELOAD =
			"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";
	static final String KEPT_TINT =
			"(ILnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
			+ "Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/level/block/state/BlockState;"
			+ "Lnet/minecraft/world/level/material/FluidState;)I";

	private FabricRenderingFluidsMixinAdapter() {
	}

	/** @return 1 when the five stale handlers were dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.methods == null) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;

		ClassNode host = targets.apply(HOST);
		if (host == null || host.methods == null) return 0;
		if (method(host, "setupSprites", "()V") == null) return 0;
		MethodNode tesselate = method(host, "tesselate", TESSELATE_DESC);
		if (tesselate == null) return 0;
		if (field(host, "lavaIcons", SPRITE_ARRAY) == null
				|| field(host, "waterIcons", SPRITE_ARRAY) == null
				|| field(host, "waterOverlay", SPRITE) == null) {
			return 0;
		}
		// Proof on the host: none of the five anchors exists inside tesselate any more.
		if (countCalls(tesselate, HOST, "isNeighborSameFluid", FLUID_PAIR) != 0) return 0;
		if (countCalls(tesselate, BLOCK_STATE, "getBlock", GET_BLOCK) != 0) return 0;
		if (countFieldReads(tesselate, "waterOverlay") != 0) return 0;
		// modTintColor still needs its CONSTANT intValue=16 anchor.
		if (!hasIntConstant(tesselate, 16)) return 0;

		// The three working handlers must still be present before we touch the dead five.
		MethodNode reload = method(mixin, "onResourceReloadReturn", KEPT_RELOAD);
		// onHeadRender takes the five tesselate parameters plus CallbackInfo.
		MethodNode head = method(mixin, "onHeadRender", "(Lnet/minecraft/world/level/BlockAndTintGetter;"
				+ "Lnet/minecraft/core/BlockPos;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;"
				+ "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
		MethodNode tint = method(mixin, "modTintColor", KEPT_TINT);
		if (reload == null || head == null || tint == null) return 0;
		if (uniqueAnnotation(reload, INJECT) == null
				|| uniqueAnnotation(head, INJECT) == null
				|| uniqueAnnotation(tint, MODIFY_VARIABLE) == null) {
			return 0;
		}

		MethodNode lava = method(mixin, "modLavaCheck", "(Z)Z");
		MethodNode sprites = method(mixin, "modSpriteArray", "(" + SPRITE_ARRAY + ")" + SPRITE_ARRAY);
		MethodNode overlay = method(mixin, "modWaterOverlaySprite",
				"(L" + HOST + ";)" + SPRITE);
		MethodNode overlayBlock = method(mixin, "getOverlayBlock",
				"(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/level/block/Block;");
		MethodNode sideSprite = method(mixin, "modSideSpriteForOverlay", "(" + SPRITE + ")" + SPRITE);
		if (lava == null || sprites == null || overlay == null || overlayBlock == null || sideSprite == null) {
			return 0;
		}
		if (!isStaleHandler(lava, MODIFY_VARIABLE, "INVOKE", FLUID_SAME_TARGETS)
				|| !isStaleHandler(sprites, MODIFY_VARIABLE, "INVOKE", FLUID_SAME_TARGETS)
				|| !isStaleHandler(overlay, REDIRECT, "FIELD", OVERLAY_FIELD_TARGETS)
				|| !isStaleHandler(overlayBlock, REDIRECT, "INVOKE", GET_BLOCK_TARGETS)
				|| !isStaleHandler(sideSprite, MODIFY_VARIABLE, "INVOKE", GET_BLOCK_TARGETS)) {
			return 0;
		}
		for (MethodNode dead : List.of(lava, sprites, overlay, overlayBlock, sideSprite)) {
			if (calledElsewhere(mixin, dead)) return 0;
		}

		mixin.methods.remove(lava);
		mixin.methods.remove(sprites);
		mixin.methods.remove(overlay);
		mixin.methods.remove(overlayBlock);
		mixin.methods.remove(sideSprite);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": modLavaCheck, modSpriteArray, modWaterOverlaySprite, getOverlayBlock and "
				+ "modSideSpriteForOverlay dropped - merged LiquidBlockRenderer.tesselate no longer calls "
				+ "isNeighborSameFluid/BlockState.getBlock or reads waterOverlay; onHeadRender, "
				+ "onResourceReloadReturn and modTintColor still apply, and the tesselate shim still "
				+ "supplies Fabric fluid sprites and tint");
		return 1;
	}

	private static boolean isStaleHandler(MethodNode handler, String annotationDesc, String atValue,
			Set<String> targets) {
		AnnotationNode annotation = uniqueAnnotation(handler, annotationDesc);
		if (annotation == null) return false;
		if (!hasSelector(MixinFit.stringList(MixinFit.value(annotation, "method")), "tesselate")) return false;
		List<AnnotationNode> ats = MixinFit.atNodes(annotation);
		if (ats.size() != 1) return false;
		AnnotationNode at = ats.getFirst();
		if (!atValue.equals(MixinFit.asString(MixinFit.value(at, "value")))) return false;
		String target = MixinFit.asString(MixinFit.value(at, "target"));
		return targets.contains(target);
	}

	private static boolean hasSelector(List<String> methods, String name) {
		for (String method : methods) {
			if (method.equals(name) || method.startsWith(name + "(")) return true;
		}
		return false;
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

	private static int countFieldReads(MethodNode method, String name) {
		int count = 0;
		if (method.instructions == null) return 0;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof FieldInsnNode field && name.equals(field.name)) count++;
		}
		return count;
	}

	private static boolean hasIntConstant(MethodNode method, int value) {
		if (method.instructions == null) return false;
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof IntInsnNode push && push.getOpcode() == Opcodes.BIPUSH
					&& push.operand == value) {
				return true;
			}
			if (insn instanceof org.objectweb.asm.tree.InsnNode simple) {
				if (value >= -1 && value <= 5
						&& simple.getOpcode() == Opcodes.ICONST_0 + value) return true;
			}
		}
		return false;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode m : owner.methods) {
			if (name.equals(m.name) && desc.equals(m.desc)) return m;
		}
		return null;
	}

	private static FieldNode field(ClassNode owner, String name, String desc) {
		for (FieldNode f : owner.fields) {
			if (name.equals(f.name) && desc.equals(f.desc)) return f;
		}
		return null;
	}

	private static AnnotationNode uniqueAnnotation(MethodNode handler, String descriptor) {
		AnnotationNode found = null;
		int count = 0;
		if (handler.visibleAnnotations != null) {
			for (AnnotationNode a : handler.visibleAnnotations) {
				if (descriptor.equals(a.desc)) {
					found = a;
					count++;
				}
			}
		}
		if (handler.invisibleAnnotations != null) {
			for (AnnotationNode a : handler.invisibleAnnotations) {
				if (descriptor.equals(a.desc)) count++;
			}
		}
		return count == 1 ? found : null;
	}

	private static boolean calledElsewhere(ClassNode mixin, MethodNode handler) {
		for (MethodNode m : mixin.methods) {
			if (m == handler || m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call && handler.name.equals(call.name)
						&& handler.desc.equals(call.desc)) {
					return true;
				}
			}
		}
		return false;
	}
}
