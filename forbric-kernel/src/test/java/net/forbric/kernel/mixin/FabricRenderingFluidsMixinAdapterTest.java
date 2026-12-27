package net.forbric.kernel.mixin;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Exercises the Fabric fluid renderer mixin drop against synthetic merged-host and mixin shapes. */
@ResourceLock("system-properties")
class FabricRenderingFluidsMixinAdapterTest {
	private static final String HOST = "net/minecraft/client/renderer/block/LiquidBlockRenderer";
	private static final String MIXIN = "net/fabricmc/fabric/mixin/client/rendering/fluid/FluidRendererMixin";
	private static final String SPRITE = "Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;";
	private static final String SPRITE_ARRAY = "[" + SPRITE;
	private static final String TESSELATE =
			"(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;"
			+ "Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/world/level/block/state/BlockState;"
			+ "Lnet/minecraft/world/level/material/FluidState;)V";
	private static final String CALLBACK = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
	private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
	private static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
	private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";
	private static final String FLUID_SAME_YARN = "Lnet/minecraft/client/render/block/FluidRenderer;isSameFluid("
			+ "Lnet/minecraft/fluid/FluidState;Lnet/minecraft/fluid/FluidState;)Z";
	private static final String OVERLAY_YARN = "Lnet/minecraft/client/render/block/FluidRenderer;waterOverlaySprite:"
			+ "Lnet/minecraft/client/texture/Sprite;";
	private static final String GET_BLOCK_YARN = "Lnet/minecraft/block/BlockState;getBlock()Lnet/minecraft/block/Block;";
	private static final String[] STALE = {
			"modLavaCheck", "modSpriteArray", "modWaterOverlaySprite", "getOverlayBlock", "modSideSpriteForOverlay"
	};

	@AfterEach void reset() { System.clearProperty(FabricRenderingFluidsMixinAdapter.PROPERTY); }

	@Test void theMeasuredOneTwentyOneShapeDropsOnlyTheFiveStaleHandlers() {
		ClassNode mixin = mixin();
		assertEquals(1, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));
		for (String name : STALE) assertNull(method(mixin, name), name + " should be dropped");
		assertNotNull(method(mixin, "onResourceReloadReturn"));
		assertNotNull(method(mixin, "onHeadRender"));
		assertNotNull(method(mixin, "modTintColor"));
		assertEquals(3, mixin.methods.size());
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));
		assertEquals(3, mixin.methods.size());
	}

	@Test void officialNamesInTheAnnotationTargetsAreAcceptedToo() {
		ClassNode mixin = mixin();
		retargetMethodAnnotation(method(mixin, "modLavaCheck"), MODIFY_VARIABLE,
				"L" + HOST + ";isNeighborSameFluid(Lnet/minecraft/world/level/material/FluidState;"
						+ "Lnet/minecraft/world/level/material/FluidState;)Z");
		retargetMethodAnnotation(method(mixin, "modWaterOverlaySprite"), REDIRECT,
				"L" + HOST + ";waterOverlay:" + SPRITE);
		retargetMethodAnnotation(method(mixin, "getOverlayBlock"), REDIRECT,
				"Lnet/minecraft/world/level/block/state/BlockState;getBlock()Lnet/minecraft/world/level/block/Block;");
		assertEquals(1, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));
	}

	@Test void aHostThatStillReadsWaterOverlayInTesselateIsRefused() {
		ClassNode mixin = mixin();
		Map<String, ClassNode> hosts = hosts();
		MethodNode tesselate = method(hosts.get(HOST), "tesselate");
		tesselate.instructions.insert(new FieldInsnNode(Opcodes.GETFIELD, HOST, "waterOverlay", SPRITE));
		tesselate.instructions.insert(new InsnNode(Opcodes.POP));
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts::get));
		for (String name : STALE) assertNotNull(method(mixin, name), name + " must stay when refused");
	}

	@Test void aHostThatStillCallsBlockStateGetBlockIsRefused() {
		ClassNode mixin = mixin();
		Map<String, ClassNode> hosts = hosts();
		MethodNode tesselate = method(hosts.get(HOST), "tesselate");
		tesselate.instructions.insert(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
				"net/minecraft/world/level/block/state/BlockState", "getBlock",
				"()Lnet/minecraft/world/level/block/Block;", false));
		tesselate.instructions.insert(new InsnNode(Opcodes.POP));
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts::get));
	}

	@Test void aMovedTargetOrMissingHandlerIsRefused() {
		ClassNode mixin = mixin();
		retargetMethodAnnotation(method(mixin, "modSpriteArray"), MODIFY_VARIABLE,
				"Lnet/minecraft/client/renderer/block/LiquidBlockRenderer;isNeighborSameFluid(II)Z");
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));

		mixin = mixin();
		mixin.methods.remove(method(mixin, "getOverlayBlock"));
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));

		mixin = mixin();
		mixin.methods.remove(method(mixin, "modTintColor"));
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));
	}

	@Test void aHandlerCalledFromAnotherMethodOrWithThePropertyOffIsRefused() {
		ClassNode mixin = mixin();
		MethodNode reload = method(mixin, "onResourceReloadReturn");
		reload.instructions.insert(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, MIXIN, "modLavaCheck", "(Z)Z", false));
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin, hosts()::get));

		System.setProperty(FabricRenderingFluidsMixinAdapter.PROPERTY, "off");
		assertEquals(0, FabricRenderingFluidsMixinAdapter.adapt(mixin(), hosts()::get));
	}

	private static void retargetMethodAnnotation(MethodNode handler, String annotationDesc, String target) {
		AnnotationNode annotation = null;
		for (AnnotationNode a : handler.visibleAnnotations) if (annotationDesc.equals(a.desc)) annotation = a;
		assertNotNull(annotation, "missing annotation " + annotationDesc + " on " + handler.name);
		for (AnnotationNode at : MixinFit.atNodes(annotation)) {
			boolean replaced = false;
			for (int i = 0; i < at.values.size(); i += 2) {
				if ("target".equals(at.values.get(i))) {
					at.values.set(i + 1, target);
					replaced = true;
				}
			}
			assertTrue(replaced, "missing target on " + handler.name);
		}
	}

	private static ClassNode mixin() {
		ClassNode mixin = new ClassNode();
		mixin.name = MIXIN;

		MethodNode reload = handler("onResourceReloadReturn",
				"(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
		reload.visibleAnnotations = new ArrayList<>(List.of(
				annotation(INJECT, List.of("tesselate" + TESSELATE), List.of(at("RETURN", null)))));
		mixin.methods.add(reload);

		MethodNode head = handler("onHeadRender", "(Lnet/minecraft/world/level/BlockAndTintGetter;"
				+ "Lnet/minecraft/core/BlockPos;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;"
				+ "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
		head.visibleAnnotations = new ArrayList<>(List.of(
				annotation(INJECT, List.of("tesselate" + TESSELATE), List.of(at("HEAD", null)))));
		mixin.methods.add(head);

		MethodNode tint = handler("modTintColor", "(ILnet/minecraft/world/level/BlockAndTintGetter;"
				+ "Lnet/minecraft/core/BlockPos;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
				+ "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)I");
		tint.visibleAnnotations = new ArrayList<>(List.of(
				annotation(MODIFY_VARIABLE, List.of("tesselate" + TESSELATE), List.of(at("CONSTANT", null)))));
		mixin.methods.add(tint);

		MethodNode lava = handler("modLavaCheck", "(Z)Z");
		lava.visibleAnnotations = new ArrayList<>(List.of(
				annotation(MODIFY_VARIABLE, List.of("tesselate" + TESSELATE), List.of(at("INVOKE", FLUID_SAME_YARN)))));
		mixin.methods.add(lava);

		MethodNode sprites = handler("modSpriteArray", "(" + SPRITE_ARRAY + ")" + SPRITE_ARRAY);
		sprites.visibleAnnotations = new ArrayList<>(List.of(
				annotation(MODIFY_VARIABLE, List.of("tesselate" + TESSELATE), List.of(at("INVOKE", FLUID_SAME_YARN)))));
		mixin.methods.add(sprites);

		MethodNode overlay = handler("modWaterOverlaySprite", "(L" + HOST + ";)" + SPRITE);
		overlay.visibleAnnotations = new ArrayList<>(List.of(
				annotation(REDIRECT, List.of("tesselate" + TESSELATE), List.of(at("FIELD", OVERLAY_YARN)))));
		mixin.methods.add(overlay);

		MethodNode block = handler("getOverlayBlock",
				"(Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/level/block/Block;");
		block.visibleAnnotations = new ArrayList<>(List.of(
				annotation(REDIRECT, List.of("tesselate" + TESSELATE), List.of(at("INVOKE", GET_BLOCK_YARN)))));
		mixin.methods.add(block);

		MethodNode side = handler("modSideSpriteForOverlay", "(" + SPRITE + ")" + SPRITE);
		side.visibleAnnotations = new ArrayList<>(List.of(
				annotation(MODIFY_VARIABLE, List.of("tesselate" + TESSELATE), List.of(at("INVOKE", GET_BLOCK_YARN)))));
		mixin.methods.add(side);
		return mixin;
	}

	private static MethodNode handler(String name, String desc) {
		MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, name, desc, null, null);
		m.instructions.add(new InsnNode(Opcodes.RETURN));
		return m;
	}

	private static AnnotationNode annotation(String desc, List<String> methods, List<AnnotationNode> ats) {
		AnnotationNode annotation = new AnnotationNode(desc);
		annotation.values = new ArrayList<>();
		annotation.values.add("method");
		annotation.values.add(new ArrayList<>(methods));
		annotation.values.add("at");
		annotation.values.add(new ArrayList<>(ats));
		return annotation;
	}

	private static AnnotationNode at(String value, String target) {
		AnnotationNode at = new AnnotationNode(AT);
		at.values = new ArrayList<>();
		at.values.add("value");
		at.values.add(value);
		if (target != null) {
			at.values.add("target");
			at.values.add(target);
		}
		return at;
	}

	private static Map<String, ClassNode> hosts() {
		ClassNode host = new ClassNode();
		host.name = HOST;
		host.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "lavaIcons", SPRITE_ARRAY, null, null));
		host.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "waterIcons", SPRITE_ARRAY, null, null));
		host.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, "waterOverlay", SPRITE, null, null));

		MethodNode setup = new MethodNode(Opcodes.ACC_PROTECTED, "setupSprites", "()V", null, null);
		setup.instructions.add(new InsnNode(Opcodes.RETURN));
		host.methods.add(setup);

		MethodNode tesselate = new MethodNode(Opcodes.ACC_PUBLIC, "tesselate", TESSELATE, null, null);
		tesselate.instructions.add(new IntInsnNode(Opcodes.BIPUSH, 16));
		tesselate.instructions.add(new InsnNode(Opcodes.RETURN));
		host.methods.add(tesselate);

		Map<String, ClassNode> hosts = new HashMap<>();
		hosts.put(HOST, host);
		return hosts;
	}

	private static MethodNode method(ClassNode owner, String name) {
		for (MethodNode m : owner.methods) if (name.equals(m.name)) return m;
		return null;
	}
}
