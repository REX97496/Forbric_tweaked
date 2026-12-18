/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Moves fabric-renderer-indigo's {@code SectionBuilderMixin} handlers onto the live chunk-compile overload
 * of the merged base. NeoForge split {@code SectionCompiler.compile} into a 4-arg delegate and a 5-arg body
 * taking the additional section-geometry renderers list; Fabric's setup {@code @Inject} (before the block loop),
 * its {@code @Inject} at RETURN and its {@code @Redirect} of the block render call all name the 4-arg overload,
 * which is only a delegate. Left there none of the three attach and FRAPI block models never get an Indigo
 * terrain render context.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c -l}) and the remapped guest jar:
 * <ul>
 * <li>the 4-arg {@code compile(SectionPos, RenderChunkRegion, VertexSorting, SectionBufferBuilderPack)} is a
 * single delegate call to the 5-arg overload; the 5-arg {@code compile(..., List)} makes exactly one
 * {@code BlockPos.betweenClosed} call (offset 75) and exactly one 10-arg
 * {@code BlockRenderDispatcher.renderBatched(..., ModelData, RenderType)} call (offset 381).
 * <li>{@code hookBuild} captures the builder map with MixinExtras {@code @Local(ordinal=0)}; the live compile
 * has a {@code Ljava/util/Map;} local (slot 11, in scope from offset 66 to 542) that the sugar can bind.
 * <li>{@code hookBuildRenderBlock} redirects the 8-arg {@code renderBlock}; the merged call is the 10-arg
 * {@code renderBatched} overload, so the handler gains {@code ModelData} and {@code RenderType} parameters
 * (slots 9 and 10) and its body's fall-through call gets the same two arguments appended; the local
 * {@code model} shifts from slot 9 to 11.
 * </ul>
 *
 * <p>{@code -Dforbric.fabricIndigo=off} leaves the mixin as written.
 */
public final class FabricIndigoSectionBuilderMixinAdapter {
	/** {@code off} leaves the anchors as written. */
	public static final String PROPERTY = "forbric.fabricIndigo";

	static final String MIXIN = "net/fabricmc/fabric/mixin/client/indigo/renderer/SectionBuilderMixin";
	static final String TARGET = "net/minecraft/client/renderer/chunk/SectionCompiler";

	private static final String RESULTS = "Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;";
	private static final String ARGS = "Lnet/minecraft/core/SectionPos;"
			+ "Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
			+ "Lcom/mojang/blaze3d/vertex/VertexSorting;"
			+ "Lnet/minecraft/client/renderer/SectionBufferBuilderPack;";
	private static final String OLD_DESC = "(" + ARGS + ")" + RESULTS;
	private static final String LIVE_DESC = "(" + ARGS + "Ljava/util/List;)" + RESULTS;
	private static final String SELECTOR_OLD = "compile" + OLD_DESC;
	private static final String SELECTOR_LIVE = "compile" + LIVE_DESC;

	private static final String BETWEEN = "Lnet/minecraft/core/BlockPos;betweenClosed(Lnet/minecraft/core/BlockPos;"
			+ "Lnet/minecraft/core/BlockPos;)Ljava/lang/Iterable;";
	private static final String YARN_ITERATE = "Lnet/minecraft/util/math/BlockPos;iterate(Lnet/minecraft/util/math/BlockPos;"
			+ "Lnet/minecraft/util/math/BlockPos;)Ljava/lang/Iterable;";
	private static final String DISPATCHER = "Lnet/minecraft/client/renderer/block/BlockRenderDispatcher;";
	private static final String STATE = "Lnet/minecraft/world/level/block/state/BlockState;";
	private static final String POS = "Lnet/minecraft/core/BlockPos;";
	private static final String VIEW = "Lnet/minecraft/world/level/BlockAndTintGetter;";
	private static final String POSE = "Lcom/mojang/blaze3d/vertex/PoseStack;";
	private static final String VERTEX = "Lcom/mojang/blaze3d/vertex/VertexConsumer;";
	private static final String RANDOM = "Lnet/minecraft/util/RandomSource;";
	private static final String RENDER_ARGS = STATE + POS + VIEW + POSE + VERTEX + "Z" + RANDOM;
	private static final String EXTRA = "Lnet/neoforged/neoforge/client/model/data/ModelData;"
			+ "Lnet/minecraft/client/renderer/RenderType;";
	private static final String RENDER_8 = DISPATCHER + "renderBatched(" + RENDER_ARGS + ")V";
	private static final String RENDER_10 = DISPATCHER + "renderBatched(" + RENDER_ARGS + EXTRA + ")V";
	private static final String YARN_RENDER = "Lnet/minecraft/client/render/block/BlockRenderManager;renderBlock("
			+ "Lnet/minecraft/block/BlockState;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/world/BlockRenderView;"
			+ "Lnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/VertexConsumer;Z"
			+ "Lnet/minecraft/util/math/random/Random;)V";
	private static final String CB = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
	private static final String HOOK_BUILD_DESC = "(" + ARGS + CB + "Ljava/util/Map;)V";
	private static final String HOOK_BUILD_NEW = "(" + ARGS + "Ljava/util/List;" + CB + "Ljava/util/Map;)V";
	private static final String HOOK_RETURN_DESC = "(" + ARGS + CB + ")V";
	private static final String HOOK_RETURN_NEW = "(" + ARGS + "Ljava/util/List;" + CB + ")V";
	private static final String HOOK_RENDER_DESC = "(" + DISPATCHER + RENDER_ARGS + ")V";
	private static final String HOOK_RENDER_NEW = "(" + DISPATCHER + RENDER_ARGS + EXTRA + ")V";
	private static final String LOCAL_SUGAR = "Lcom/llamalad7/mixinextras/sugar/Local;";

	private FabricIndigoSectionBuilderMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;
		ClassNode target = targets.apply(TARGET);
		if (target == null || target.methods == null) return 0;
		MethodNode stub = method(target, "compile", OLD_DESC);
		MethodNode live = method(target, "compile", LIVE_DESC);
		if (stub == null || live == null) return 0;
		// The proof: the short overload is only a delegate, the body with both anchors is the 5-arg overload,
		// and the builder map the setup handler asks for exists in that body's local variable table.
		if (calls(stub, TARGET, "compile", LIVE_DESC) != 1 || calls(stub, BETWEEN) != 0
				|| calls(stub, RENDER_10) != 0
				|| calls(live, BETWEEN) != 1 || calls(live, RENDER_10) != 1 || calls(live, RENDER_8) != 0) {
			return 0;
		}
		if (live.localVariables == null
				|| live.localVariables.stream().noneMatch(v -> "Ljava/util/Map;".equals(v.desc))) {
			return 0;
		}
		MethodNode build = method(mixin, "hookBuild", HOOK_BUILD_DESC);
		MethodNode draw = method(mixin, "hookBuildRenderBlock", HOOK_RENDER_DESC);
		MethodNode done = method(mixin, "hookBuildReturn", HOOK_RETURN_DESC);
		if (build == null || draw == null || done == null) return 0;
		AnnotationNode buildInj = MixinFit.injectorOf(build);
		AnnotationNode drawInj = MixinFit.injectorOf(draw);
		AnnotationNode doneInj = MixinFit.injectorOf(done);
		if (!anchor(buildInj, "Inject", mixin, "INVOKE", YARN_ITERATE)
				|| !anchor(drawInj, "Redirect", mixin, "INVOKE", YARN_RENDER)
				|| !anchor(doneInj, "Inject", mixin, "RETURN", null)) {
			return 0;
		}
		if (build.invisibleParameterAnnotations == null || build.invisibleParameterAnnotations.length != 6
				|| build.invisibleParameterAnnotations[5] == null
				|| build.invisibleParameterAnnotations[5].stream().noneMatch(a -> LOCAL_SUGAR.equals(a.desc))) {
			return 0;
		}
		if (draw.visibleParameterAnnotations != null && draw.visibleParameterAnnotations.length != 8) return 0;
		if (draw.invisibleParameterAnnotations != null && draw.invisibleParameterAnnotations.length != 8) return 0;
		MethodInsnNode call = callNode(draw, RENDER_8);
		if (call == null) return 0;

		// Every proof passed - mutate all three handlers together (they share the compile body's state).
		setMethod(buildInj, SELECTOR_LIVE);
		setMethod(drawInj, SELECTOR_LIVE);
		setMethod(doneInj, SELECTOR_LIVE);
		set(MixinFit.atNodes(drawInj).get(0), "target", RENDER_10);

		build.desc = HOOK_BUILD_NEW;
		build.signature = null;
		insertParam(build, 6, 4, "additionalRenderers", 5);

		done.desc = HOOK_RETURN_NEW;
		done.signature = null;
		insertParam(done, 5, 4, "additionalRenderers", 5);

		draw.desc = HOOK_RENDER_NEW;
		draw.signature = null;
		if (draw.visibleParameterAnnotations != null) {
			draw.visibleParameterAnnotations = java.util.Arrays.copyOf(draw.visibleParameterAnnotations,
					draw.visibleParameterAnnotations.length + 2);
			draw.visibleAnnotableParameterCount = draw.visibleParameterAnnotations.length;
		}
		if (draw.invisibleParameterAnnotations != null) {
			draw.invisibleParameterAnnotations = java.util.Arrays.copyOf(draw.invisibleParameterAnnotations,
					draw.invisibleParameterAnnotations.length + 2);
			draw.invisibleAnnotableParameterCount = draw.invisibleParameterAnnotations.length;
		}
		if (draw.parameters != null && draw.parameters.size() == 8) {
			draw.parameters.add(new ParameterNode("modelData", 0));
			draw.parameters.add(new ParameterNode("renderType", 0));
		}
		shiftSlots(draw, 9, 2);
		draw.maxLocals += 2;
		draw.maxStack = Math.max(draw.maxStack, 10);
		// The fall-through path forwarded the vanilla 8-arg call; carry the two arguments the merged call supplies.
		call.desc = descOf(RENDER_10);
		draw.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 9));
		draw.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 10));

		ForbricLog.info("[Forbric/Mixin] %s: 3 handler(s) moved to %s.%s - the 4-arg overload is a delegate in the"
				+ " merged base; hookBuild gains the additional-renderers List parameter, hookBuildReturn follows,"
				+ " and hookBuildRenderBlock now redirects the 10-arg renderBatched (ModelData, RenderType forwarded)",
				mixin.name.replace('/', '.'), target.name.replace('/', '.'), SELECTOR_LIVE);
		return 3;
	}

	/**
	 * The single anchor of an injector naming the 4-arg compile selector, at the expected {@code @At}; the spelled
	 * target must be the Yarn member the guest refmap answers for it (or that answer itself).
	 */
	private static boolean anchor(AnnotationNode injector, String kind, ClassNode mixin, String atValue,
			String yarnTarget) {
		if (injector == null || !("Lorg/spongepowered/asm/mixin/injection/" + kind + ";").equals(injector.desc)) {
			return false;
		}
		if (MixinFit.value(injector, "slice") != null) return false;
		List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
		if (selectors.size() != 1) return false;
		String selector = selectors.get(0);
		if (!selector.equals(SELECTOR_OLD) && !selector.equals("compile")) {
			String resolved = MixinCapturedLocalsShim.refmapAnswer(mixin.name, selector);
			if (resolved == null || !resolved.endsWith(";" + SELECTOR_OLD)) return false;
		}
		List<AnnotationNode> ats = MixinFit.atNodes(injector);
		if (ats.size() != 1) return false;
		AnnotationNode at = ats.get(0);
		if (!atValue.equals(MixinFit.value(at, "value"))) return false;
		if (yarnTarget != null) {
			Object spelled = MixinFit.value(at, "target");
			if (!(spelled instanceof String s)) return false;
			if (!s.equals(yarnTarget)) {
				String answer = MixinCapturedLocalsShim.refmapAnswer(mixin.name, yarnTarget);
				if (answer == null || !s.equals(answer)) return false;
			}
		}
		Object ordinal = MixinFit.value(at, "ordinal");
		if (ordinal != null && !Integer.valueOf(0).equals(ordinal)) return false;
		return true;
	}

	/** Inserts one reference parameter (the live compile's additional-renderers List) at parameter index {@code at}. */
	private static void insertParam(MethodNode method, int oldCount, int at, String name, int slotThreshold) {
		if (method.invisibleParameterAnnotations != null) {
			List<AnnotationNode>[] src = method.invisibleParameterAnnotations;
			@SuppressWarnings("unchecked")
			List<AnnotationNode>[] dst = new List[src.length + 1];
			for (int i = 0; i < src.length; i++) dst[i < at ? i : i + 1] = src[i];
			method.invisibleParameterAnnotations = dst;
			method.invisibleAnnotableParameterCount = dst.length;
		}
		if (method.visibleParameterAnnotations != null) {
			List<AnnotationNode>[] src = method.visibleParameterAnnotations;
			@SuppressWarnings("unchecked")
			List<AnnotationNode>[] dst = new List[src.length + 1];
			for (int i = 0; i < src.length; i++) dst[i < at ? i : i + 1] = src[i];
			method.visibleParameterAnnotations = dst;
			method.visibleAnnotableParameterCount = dst.length;
		}
		if (method.parameters != null && method.parameters.size() == oldCount) {
			method.parameters.add(at, new ParameterNode(name, 0));
		}
		shiftSlots(method, slotThreshold, 1);
		method.maxLocals += 1;
	}

	private static void shiftSlots(MethodNode method, int threshold, int delta) {
		for (AbstractInsnNode insn : method.instructions.toArray()) {
			if (insn instanceof VarInsnNode var && var.var >= threshold) var.var += delta;
		}
		if (method.localVariables != null) {
			for (LocalVariableNode lv : method.localVariables) {
				if (lv.index >= threshold) lv.index += delta;
			}
		}
	}

	private static void setMethod(AnnotationNode annotation, String selector) {
		for (int i = 0; i < annotation.values.size(); i += 2) {
			if ("method".equals(annotation.values.get(i))) annotation.values.set(i + 1, new ArrayList<>(List.of(selector)));
		}
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	private static String descOf(String selector) {
		int paren = selector.indexOf('(');
		return paren < 0 ? "" : selector.substring(paren);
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

	private static int calls(MethodNode body, String owner, String name, String desc) {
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
