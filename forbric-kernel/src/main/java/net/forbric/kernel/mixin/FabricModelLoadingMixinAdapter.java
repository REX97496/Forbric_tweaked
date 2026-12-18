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
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ParameterNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Moves fabric-model-loading-api-v1's {@code ModelLoaderBakerImplMixin} wrap onto the overload of
 * {@code ModelBakery$ModelBakerImpl.bake} whose body makes the call it anchors on.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}): {@code ModelBakerImpl.bake(ResourceLocation,
 * ModelState)} is a six-instruction delegate ({@code aload_0; aload_1; aload_2; aload_0.getfield
 * modelTextureGetter; invokevirtual bake(ResourceLocation, ModelState, Function); areturn}); the body — the
 * {@code BakedCacheKey} lookup, the {@code getModel} call and the single
 * {@code bakeUncached(UnbakedModel, ModelState, Function)} call the handler anchors on — is in
 * {@code bake(ResourceLocation, ModelState, Function)}. The fabric handler names the 2-arg overload, so Mixin
 * reports "did not attach" and Fabric's {@code ModelLoadingEventDispatcher.modifyModelBeforeBake}/{@code
 * modifyModelAfterBake} hooks never run:
 *
 * <ul>
 *   <li>{@code wrapInnerBake(ModelBaker, UnbakedModel, ModelState, Operation, ResourceLocation)} is a
 *       {@code @WrapOperation} at the Yarn-spelled {@code ModelLoader$BakerImpl.bake(UnbakedModel,
 *       ModelBakeSettings)} call with a trailing {@code ResourceLocation id} surrogate.</li>
 * </ul>
 *
 * <p>The move is only made when the target and the handler prove it: the 2-arg bake is a pure delegate to the 3-arg
 * one, the 3-arg body calls {@code bakeUncached(UnbakedModel, ModelState, Function)} exactly once, and the handler's
 * bytecode is the straight-line measured shape with the {@code Operation.call(new Object[]{self, unbaked, settings})}
 * bundle. The selector and the {@code @At} target then name the 3-arg pair, the handler gains the {@code Function}
 * argument at its fourth parameter (shifting the {@code Operation}, the surrogate and the two locals by one slot), and
 * the argument bundle handed to {@code Operation.call} gains the {@code Function} as its fourth element. The body and
 * its slots for everything the new parameter does not precede are otherwise untouched.
 *
 * <p>{@code -Dforbric.fabricModelLoading=off} leaves the mixin as written.
 */
public final class FabricModelLoadingMixinAdapter {
	/** {@code off} leaves the mixin as written. */
	public static final String PROPERTY = "forbric.fabricModelLoading";

	private static final String MIXIN = "net/fabricmc/fabric/mixin/client/model/loading/ModelLoaderBakerImplMixin";
	private static final String TARGET = "net/minecraft/client/resources/model/ModelBakery$ModelBakerImpl";
	private static final String HANDLER = "wrapInnerBake";
	private static final String LOCATION = "Lnet/minecraft/resources/ResourceLocation;";
	private static final String STATE = "Lnet/minecraft/client/resources/model/ModelState;";
	private static final String FUNCTION = "Ljava/util/function/Function;";
	private static final String UNBAKED = "Lnet/minecraft/client/resources/model/UnbakedModel;";
	private static final String BAKED = "Lnet/minecraft/client/resources/model/BakedModel;";
	private static final String BAKER = "Lnet/minecraft/client/resources/model/ModelBaker;";
	private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String STUB_SELECTOR = "bake(" + LOCATION + STATE + ")" + BAKED;
	private static final String LIVE_SELECTOR = "bake(" + LOCATION + STATE + FUNCTION + ")" + BAKED;
	private static final String UNBAKED_LIVE_DESC = "(" + UNBAKED + STATE + FUNCTION + ")" + BAKED;
	private static final String UNBAKED_SELECTOR = "bakeUncached" + UNBAKED_LIVE_DESC;
	private static final String AT_OLD = "Lnet/minecraft/client/render/model/ModelLoader$BakerImpl;bake("
			+ "Lnet/minecraft/client/render/model/UnbakedModel;Lnet/minecraft/client/render/model/ModelBakeSettings;)"
			+ "Lnet/minecraft/client/render/model/BakedModel;";
	private static final String AT_NEW = "L" + TARGET + ";" + UNBAKED_SELECTOR;
	private static final String OLD_HANDLER = "(" + BAKER + UNBAKED + STATE + OPERATION + LOCATION + ")" + BAKED;
	private static final String NEW_HANDLER = "(" + BAKER + UNBAKED + STATE + FUNCTION + OPERATION + LOCATION + ")"
			+ BAKED;
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String COERCE = "Lorg/spongepowered/asm/mixin/injection/Coerce;";

	private FabricModelLoadingMixinAdapter() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name)) return 0;
		if (!MixinFit.mixinTargets(mixin).equals(List.of(TARGET))) return 0;
		ClassNode target = targets.apply(TARGET);
		if (target == null || target.methods == null) return 0;

		MethodNode stub = method(target, "bake", "(" + LOCATION + STATE + ")" + BAKED);
		MethodNode live = method(target, "bake", "(" + LOCATION + STATE + FUNCTION + ")" + BAKED);
		if (stub == null || live == null) return 0;
		// The 2-arg bake is the pure delegate NeoForge's patch left; the body is in the 3-arg overload.
		if (calls(stub, TARGET, "bake", "(" + LOCATION + STATE + FUNCTION + ")" + BAKED) != 1) return 0;
		if (methodCalls(stub) != 1) return 0;
		if (calls(live, TARGET, "bakeUncached", UNBAKED_LIVE_DESC) != 1) return 0;

		MethodNode handler = method(mixin, HANDLER, OLD_HANDLER);
		if (handler == null) return 0;
		AnnotationNode wrap = MixinFit.injectorOf(handler);
		if (wrap == null || !WRAP_OPERATION.equals(wrap.desc)) return 0;
		if (!MixinFit.stringList(MixinFit.value(wrap, "method")).equals(List.of(STUB_SELECTOR))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(wrap);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.value(at, "value")) || MixinFit.value(at, "ordinal") != null
				|| MixinFit.value(at, "shift") != null) return 0;
		Object spelled = MixinFit.value(at, "target");
		if (!AT_OLD.equals(spelled) && !AT_NEW.equals(spelled)) return 0;
		if (!coerced(handler)) return 0;

		// Prove the measured body before touching a single instruction.
		AbstractInsnNode size = operationBundle(handler);
		if (size == null) return 0;

		set(wrap, "method", new ArrayList<>(List.of(LIVE_SELECTOR)));
		set(at, "target", AT_NEW);

		// Shift the old locals past the new Function parameter: operation 4→5, id 5→6, dispatcher 6→7, model 7→8.
		for (AbstractInsnNode insn : handler.instructions) {
			if (insn instanceof VarInsnNode var && var.var >= 4) var.var += 1;
		}
		// Operation.call's bundle now carries the fourth argument: [self, unbakedModel, settings, textureGetter].
		AbstractInsnNode last = size;
		for (int i = 0; i < 13; i++) last = last.getNext();
		handler.instructions.set(size, new InsnNode(Opcodes.ICONST_4));
		handler.instructions.insert(last, new InsnNode(Opcodes.DUP));
		handler.instructions.insert(last.getNext(), new InsnNode(Opcodes.ICONST_3));
		handler.instructions.insert(last.getNext().getNext(), new VarInsnNode(Opcodes.ALOAD, 4));
		handler.instructions.insert(last.getNext().getNext().getNext(), new InsnNode(Opcodes.AASTORE));

		handler.invisibleParameterAnnotations = inserted(handler.invisibleParameterAnnotations, 3);
		handler.visibleParameterAnnotations = inserted(handler.visibleParameterAnnotations, 3);
		handler.invisibleAnnotableParameterCount = handler.invisibleParameterAnnotations == null ? 0
				: handler.invisibleParameterAnnotations.length;
		handler.visibleAnnotableParameterCount = handler.visibleParameterAnnotations == null ? 0
				: handler.visibleParameterAnnotations.length;
		if (handler.parameters != null) handler.parameters.add(3, new ParameterNode("textureGetter", 0));
		handler.desc = NEW_HANDLER;
		handler.signature = null;
		handler.localVariables = null;
		handler.visibleLocalVariableAnnotations = null;
		handler.invisibleLocalVariableAnnotations = null;
		handler.maxStack = Math.max(handler.maxStack, 8);
		handler.maxLocals = 9;

		ForbricLog.info("[Forbric/Mixin] %s: %s moved from the 2-arg bake delegate onto"
				+ " ModelBakerImpl.bake(ResourceLocation, ModelState, Function) and now wraps %s - the Function"
				+ " argument was added to the handler and to its Operation.call bundle", mixin.name.replace('/', '.'),
				HANDLER, UNBAKED_SELECTOR);
		return 1;
	}

	/**
	 * The measured parameter shape: five parameters, the first carrying {@code @Coerce} (the call receiver) and the
	 * rest bare (no MixinExtras sugar).
	 */
	private static boolean coerced(MethodNode handler) {
		var annotations = handler.invisibleParameterAnnotations;
		if (annotations == null || annotations.length != 5) return false;
		List<AnnotationNode> first = annotations[0];
		if (first == null || first.size() != 1 || !COERCE.equals(first.get(0).desc)) return false;
		for (int i = 1; i < annotations.length; i++) {
			if (annotations[i] != null && !annotations[i].isEmpty()) return false;
		}
		return true;
	}

	/**
	 * Proves the straight-line measured shape and returns the {@code iconst_3} that sizes the {@code Operation.call}
	 * bundle: no frames, no exception table, no iinc, every local slot within 0..7, MethodParameters (when present)
	 * of size five, and exactly one {@code iconst_3; anewarray java/lang/Object; dup; iconst_0; aload_1; aastore; dup;
	 * iconst_1; aload_2; aastore; dup; iconst_2; aload_3; aastore} followed by the
	 * {@code Operation.call([Ljava/lang/Object;)Ljava/lang/Object;} interface call.
	 */
	private static AbstractInsnNode operationBundle(MethodNode handler) {
		if (handler.tryCatchBlocks != null && !handler.tryCatchBlocks.isEmpty()) return null;
		if (handler.parameters != null && handler.parameters.size() != 5) return null;
		for (AbstractInsnNode insn : handler.instructions) {
			if (insn instanceof FrameNode) return null;
			if (insn instanceof IincInsnNode) return null;
			if (insn instanceof VarInsnNode var && (var.var < 0 || var.var > 7)) return null;
		}
		AbstractInsnNode found = null;
		for (AbstractInsnNode insn = handler.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (!matchesBundle(insn)) continue;
			if (found != null) return null;
			found = insn;
		}
		return found;
	}

	private static boolean matchesBundle(AbstractInsnNode start) {
		InsnNode size = insn(start, InsnNode.class, Opcodes.ICONST_3);
		if (size == null) return false;
		AbstractInsnNode n = size.getNext();
		if (!(n instanceof TypeInsnNode array) || array.getOpcode() != Opcodes.ANEWARRAY
				|| !"java/lang/Object".equals(array.desc)) return false;
		int[][] pattern = { { Opcodes.DUP, -1 }, { Opcodes.ICONST_0, -1 }, { Opcodes.ALOAD, 1 }, { Opcodes.AASTORE, -1 },
				{ Opcodes.DUP, -1 }, { Opcodes.ICONST_1, -1 }, { Opcodes.ALOAD, 2 }, { Opcodes.AASTORE, -1 },
				{ Opcodes.DUP, -1 }, { Opcodes.ICONST_2, -1 }, { Opcodes.ALOAD, 3 }, { Opcodes.AASTORE, -1 } };
		for (int[] step : pattern) {
			n = n.getNext();
			if (n == null || n.getOpcode() != step[0]) return false;
			if (step[0] == Opcodes.ALOAD && (!(n instanceof VarInsnNode var) || var.var != step[1])) return false;
		}
		n = n.getNext();
		return n instanceof MethodInsnNode call && call.itf && "call".equals(call.name)
				&& "([Ljava/lang/Object;)Ljava/lang/Object;".equals(call.desc)
				&& call.owner.startsWith("com/llamalad7/mixinextras/injector/wrapoperation/");
	}

	private static InsnNode insn(AbstractInsnNode node, Class<InsnNode> type, int opcode) {
		return node != null && type.isInstance(node) && node.getOpcode() == opcode ? type.cast(node) : null;
	}

	/** Inserts a {@code null} (bare parameter) at {@code index}; the old parameter at index moves up by one. */
	private static List<AnnotationNode>[] inserted(List<AnnotationNode>[] source, int index) {
		if (source == null) return null;
		@SuppressWarnings("unchecked")
		List<AnnotationNode>[] result = new List[source.length + 1];
		for (int i = 0; i < source.length; i++) result[i < index ? i : i + 1] = source[i];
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
