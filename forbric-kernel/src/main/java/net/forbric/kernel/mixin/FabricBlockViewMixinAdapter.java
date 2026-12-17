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
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Points fabric-block-view-api-v2's pair of client handlers at the {@code createRegion} overload the merged body
 * actually lives in.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}): {@code RenderRegionCache.createRegion(Level, SectionPos)}
 * is a pure delegate ({@code aload_0; aload_1; aload_2; iconst_1; invokevirtual createRegion(Level, SectionPos,
 * boolean); areturn}); the body — the {@code getChunkInfo} empty-section check, the nine-chunk loop whose
 * {@code ChunkInfo.renderChunk()} call the handler anchors on, and the two {@code areturn}s — is in
 * {@code createRegion(Level, SectionPos, boolean)}. NeoForge's signature (the extra {@code boolean} for the
 * null-on-empty-section shortcut) is the one the merge kept. Both fabric handlers ({@code copyDataForChunk} and
 * {@code createDataMap}) name the 2-arg overload, so they warn "did not attach" and block entity render data never
 * reaches a render-data-aware block entity's client renderer:
 *
 * <ul>
 *   <li>{@code copyDataForChunk} is an {@code @Inject} at the Yarn-spelled
 *       {@code ChunkRendererRegionBuilder$ClientChunk.getRenderedChunk()RenderedChunk} call (refmap:
 *       {@code RenderRegionCache$ChunkInfo.renderChunk()RenderChunk}), taking the loop's chunk through
 *       {@code @Local(ordinal=1)} and a MixinExtras {@code @Share("dataMap")} {@code LocalRef};</li>
 *   <li>{@code createDataMap} is an {@code @Inject} at {@code RETURN} ordinal 1 (the final return) taking the same
 *       shared {@code LocalRef} and handing the accumulated map to the returned {@code RenderChunkRegion}.</li>
 * </ul>
 *
 * <p>The move is only made when the target proves it: the 2-arg overload calls the 3-arg one and nothing else; the
 * 3-arg body calls {@code RenderRegionCache$ChunkInfo.renderChunk()} exactly once, has at least two returns (so the
 * handler's {@code RETURN} ordinal 1 exists) and declares two {@code ChunkInfo} locals (the first {@code getChunkInfo}
 * result plus the loop's, so {@code @Local(ordinal=1)} still names the chunk whose {@code renderChunk()} is called).
 * Both handlers are then wrapped the way {@link MixinHandlerShim} wraps arguments: a new outer method of the same name
 * carries the injector, the selector now names the 3-arg overload, the handler gains the {@code boolean} argument
 * where Mixin expects the target method's arguments, and it forwards the original parameters to the renamed body. The
 * body is not touched — its frames, LVT and parameter slots are the ones javac wrote.
 *
 * <p>{@code -Dforbric.fabricBlockView=off} leaves the mixin as written.
 */
public final class FabricBlockViewMixinAdapter {
	/** {@code off} leaves the mixin as written. */
	public static final String PROPERTY = "forbric.fabricBlockView";

	private static final String MIXIN = "net/fabricmc/fabric/mixin/blockview/client/ChunkRendererRegionBuilderMixin";
	private static final String TARGET = "net/minecraft/client/renderer/chunk/RenderRegionCache";
	private static final String CHUNK_INFO = "Lnet/minecraft/client/renderer/chunk/RenderRegionCache$ChunkInfo;";
	private static final String REGION = "Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;";
	private static final String ARGS_OLD = "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/SectionPos;)" + REGION;
	private static final String ARGS_LIVE = "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/SectionPos;Z)" + REGION;
	private static final String OLD_SELECTOR = "createRegion" + ARGS_OLD;
	private static final String LIVE_SELECTOR = "createRegion" + ARGS_LIVE;
	private static final String AT_OLD = "Lnet/minecraft/client/render/chunk/ChunkRendererRegionBuilder$ClientChunk;getRenderedChunk()Lnet/minecraft/client/render/chunk/RenderedChunk;";
	private static final String RENDER_CHUNK_DESC = "()Lnet/minecraft/client/renderer/chunk/RenderChunk;";
	private static final String RENDER_CHUNK = "renderChunk" + RENDER_CHUNK_DESC;
	private static final String AT_NEW = CHUNK_INFO + RENDER_CHUNK;
	private static final String CIR = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
	private static final String LOCAL_REF = "Lcom/llamalad7/mixinextras/sugar/ref/LocalRef;";
	private static final String HEAD = "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/SectionPos;";
	private static final String COPY = HEAD + CIR + CHUNK_INFO + LOCAL_REF + ")V";
	private static final String COPY_OUT = HEAD + "Z" + CIR + CHUNK_INFO + LOCAL_REF + ")V";
	private static final String MAP = HEAD + CIR + LOCAL_REF + ")V";
	private static final String MAP_OUT = HEAD + "Z" + CIR + LOCAL_REF + ")V";

	/**
	 * One handler shape: the name and descriptor it has, the descriptor the outer wrapper gets (with the {@code
	 * boolean} where Mixin expects the target method's arguments), the slots of the original handler's parameters in
	 * the outer (this=0, then the forwarded ones), the outer's stack/locals, and whether it anchors on the
	 * {@code renderChunk} call rather than a {@code RETURN}.
	 */
	private record Shape(String name, String desc, String outer, int[] forward, int stack, int locals, boolean call) {
	}

	private static final List<Shape> SHAPES = List.of(
			new Shape("copyDataForChunk", COPY, COPY_OUT, new int[] { 0, 1, 2, 4, 5, 6 }, 6, 7, true),
			new Shape("createDataMap", MAP, MAP_OUT, new int[] { 0, 1, 2, 4, 5 }, 5, 6, false));

	private FabricBlockViewMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;
		if (!MixinFit.mixinTargets(mixin).equals(List.of(TARGET))) return 0;
		ClassNode target = targets.apply(TARGET);
		if (target == null || target.methods == null) return 0;

		MethodNode stub = method(target, "createRegion", ARGS_OLD);
		MethodNode live = method(target, "createRegion", ARGS_LIVE);
		if (stub == null || live == null) return 0;
		// The 2-arg overload is the pure delegate NeoForge's patch left; the body is in the 3-arg one.
		if (calls(stub, TARGET, "createRegion", ARGS_LIVE) != 1 || methodCalls(stub) != 1) return 0;
		if (calls(live, "net/minecraft/client/renderer/chunk/RenderRegionCache$ChunkInfo", "renderChunk",
				RENDER_CHUNK_DESC) != 1) return 0;
		if (returns(live) < 2) return 0;
		if (live.localVariables == null || live.localVariables.stream()
				.filter(v -> CHUNK_INFO.equals(v.desc)).count() != 2) return 0;

		// Prove every handler before touching any of them: a half-moved pair would share nothing.
		List<MethodNode> handlers = new ArrayList<>();
		List<AnnotationNode> injectors = new ArrayList<>();
		List<AnnotationNode> points = new ArrayList<>();
		for (Shape shape : SHAPES) {
			MethodNode handler = method(mixin, shape.name(), shape.desc());
			if (handler == null) return 0;
			AnnotationNode injector = MixinFit.injectorOf(handler);
			if (injector == null || !"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(injector.desc)) return 0;
			if (MixinFit.value(injector, "slice") != null || MixinFit.value(injector, "locals") != null) return 0;
			if (!MixinFit.stringList(MixinFit.value(injector, "method")).equals(List.of(OLD_SELECTOR))) return 0;
			List<AnnotationNode> ats = MixinFit.atNodes(injector);
			if (ats.size() != 1) return 0;
			AnnotationNode at = ats.get(0);
			if (shape.call()) {
				if (!"INVOKE".equals(MixinFit.value(at, "value")) || MixinFit.value(at, "ordinal") != null
						|| MixinFit.value(at, "shift") != null) return 0;
				Object spelled = MixinFit.value(at, "target");
				if (!AT_OLD.equals(spelled) && !AT_NEW.equals(spelled)) return 0;
			} else {
				if (!"RETURN".equals(MixinFit.value(at, "value"))
						|| !Integer.valueOf(1).equals(MixinFit.value(at, "ordinal"))) return 0;
			}
			if (!sugars(handler, shape.call())) return 0;
			handlers.add(handler);
			injectors.add(injector);
			points.add(at);
		}

		int moved = 0;
		List<MethodNode> added = new ArrayList<>();
		for (int i = 0; i < SHAPES.size(); i++) {
			Shape shape = SHAPES.get(i);
			MethodNode handler = handlers.get(i);
			AnnotationNode injector = injectors.get(i);
			set(injector, "method", new ArrayList<>(List.of(LIVE_SELECTOR)));
			if (shape.call()) set(points.get(i), "target", AT_NEW);

			String inner = MixinHandlerShim.asideName(mixin.name, handler.name, "$forbricblockview");
			MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, handler.name, shape.outer(), null, null);
			outer.visibleAnnotations = new ArrayList<>(List.of(injector));
			outer.visibleParameterAnnotations = shifted(handler.visibleParameterAnnotations);
			outer.invisibleParameterAnnotations = shifted(handler.invisibleParameterAnnotations);
			outer.visibleAnnotableParameterCount = outer.visibleParameterAnnotations == null ? 0
					: outer.visibleParameterAnnotations.length;
			outer.invisibleAnnotableParameterCount = outer.invisibleParameterAnnotations == null ? 0
					: outer.invisibleParameterAnnotations.length;
			outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			for (int slot : shape.forward()) outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, slot));
			outer.instructions.add(MixinHandlerShim.callOwn(mixin, false, inner, handler.desc));
			outer.instructions.add(new InsnNode(Opcodes.RETURN));
			outer.maxStack = shape.stack();
			outer.maxLocals = shape.locals();

			handler.visibleAnnotations = without(handler.visibleAnnotations, injector);
			handler.invisibleAnnotations = without(handler.invisibleAnnotations, injector);
			handler.name = inner;
			added.add(outer);
			moved++;
		}
		if (moved > 0) {
			if (mixin.methods == null) mixin.methods = new ArrayList<>();
			mixin.methods.addAll(added);
			ForbricLog.info("[Forbric/Mixin] %s: %d handler(s) moved to RenderRegionCache.createRegion(Level,"
					+ " SectionPos, boolean) - the 2-arg overload is a delegate in the merged base and the body the"
					+ " @Local(ordinal=1) / @Share(\"dataMap\") pair reads is the 3-arg one", mixin.name.replace('/',
							'.'), moved);
		}
		return moved;
	}

	/**
	 * The sugar parameters each handler declares: {@code copyDataForChunk} takes {@code @Local(ordinal=1)} then
	 * {@code @Share("dataMap")}; {@code createDataMap} takes {@code @Share("dataMap")} alone.
	 */
	private static boolean sugars(MethodNode handler, boolean call) {
		var annotations = handler.invisibleParameterAnnotations;
		if (annotations == null) return false;
		if (call) {
			return annotations.length == 5
					&& sugar(annotations[3], "Local", "ordinal", 1)
					&& sugar(annotations[4], "Share", "value", "dataMap");
		}
		return annotations.length == 4 && sugar(annotations[3], "Share", "value", "dataMap");
	}

	private static boolean sugar(List<AnnotationNode> annotations, String type, String key, Object value) {
		return annotations != null && annotations.size() == 1 && annotations.stream().anyMatch(a ->
				("Lcom/llamalad7/mixinextras/sugar/" + type + ";").equals(a.desc) && value.equals(MixinFit.value(a, key)));
	}

	/**
	 * Shifts parameter annotations past the {@code boolean} inserted at index 2: indices 0,1 stay, everything from
	 * the old index 2 on moves by one.
	 */
	private static List<AnnotationNode>[] shifted(List<AnnotationNode>[] source) {
		if (source == null) return null;
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] result = new List[source.length + 1];
		for (int i = 0; i < source.length; i++) result[i < 2 ? i : i + 1] = source[i];
		return result;
	}

	private static MethodNode method(ClassNode owner, String name, String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	private static int calls(MethodNode body, String owner, String name, String desc) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
					&& call.desc.equals(desc)) {
				count++;
			}
		}
		return count;
	}

	private static int methodCalls(MethodNode body) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn instanceof MethodInsnNode) count++;
		}
		return count;
	}

	private static int returns(MethodNode body) {
		int count = 0;
		for (AbstractInsnNode insn : body.instructions) {
			if (insn.getOpcode() >= Opcodes.IRETURN && insn.getOpcode() <= Opcodes.RETURN) count++;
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

	private static List<AnnotationNode> without(List<AnnotationNode> annotations, AnnotationNode remove) {
		if (annotations == null) return null;
		List<AnnotationNode> out = new ArrayList<>(annotations);
		out.removeIf(a -> a == remove);
		return out;
	}
}
