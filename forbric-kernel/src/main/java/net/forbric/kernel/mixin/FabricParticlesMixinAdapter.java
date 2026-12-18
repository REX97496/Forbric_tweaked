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
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Makes fabric-particles-v1's two client mixins apply on the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}) and against the remapped guest jar:
 * <ul>
 * <li>{@code ParticleManagerAccessor} declares three {@code @Accessor}s: {@code getParticleAtlasTexture} (rebound to
 * {@code textureAtlas}), {@code getSpriteAwareFactories} (refmap {@code spriteAwareFactories →
 * spriteSets:Ljava/util/Map;}, which binds) and {@code getFactories} (refmap {@code factories →
 * providers:Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;}). The merged {@code ParticleEngine} no longer has an
 * {@code Int2ObjectMap} field — {@code providers} is a {@code Map<ResourceLocation, ParticleProvider<?>>} — so Mixin
 * rejects the whole interface with {@code InvalidAccessorException}. The only caller of {@code getFactories} in the
 * guest jar is {@code DirectParticleFactoryRegistry.register(ParticleType, ParticleProvider)}, and
 * {@code ForbricMergedBaseCompatTransformer} already rewrites that call to {@code ParticleEngine.register(ParticleType,
 * ParticleProvider)}, so the accessor is dead: dropping the method lets the remaining two accessors apply.
 * <li>{@code BlockDustParticleMixin} modifies the {@code BlockState} argument of
 * {@code TerrainParticle.<init>(ClientLevel, double ×6, BlockState, BlockPos)} with {@code @ModifyVariable(at = LOAD,
 * argsOnly = true, slice = @Slice(from = FIELD bCol ordinal 0, to = INVOKE BlockState.is(Block)), allow = 1)}. In
 * vanilla the slice holds one argument load ({@code aload 14}, right after {@code putfield bCol}); the merged
 * constructor replaced {@code state.is(Blocks.GRASS_BLOCK)} with {@code
 * IClientBlockExtensions.of(state).areBreakingParticlesTinted(state, level, pos)} (offset 65/73) and has no
 * {@code BlockState.is(Block)} call at all, so the slice end never resolves. Ending the slice at
 * {@code IClientBlockExtensions.of(BlockState)} (offset 65) keeps exactly one argument load in range (the same
 * {@code aload 14}) and the substituted state still reaches {@code areBreakingParticlesTinted} — the extension's
 * default answers {@code !state.is(Blocks.GRASS_BLOCK)}, so fabric's {@code Blocks.GRASS_BLOCK} replacement skips the
 * tint exactly as it did in vanilla.
 * </ul>
 *
 * <p>{@code -Dforbric.fabricParticles=off} leaves both mixins as fabric-api wrote them.
 */
public final class FabricParticlesMixinAdapter {
	/** {@code off} leaves the anchors as written. */
	public static final String PROPERTY = "forbric.fabricParticles";

	static final String ACCESSOR_MIXIN = "net/fabricmc/fabric/mixin/client/particle/ParticleManagerAccessor";
	static final String DUST_MIXIN = "net/fabricmc/fabric/mixin/client/particle/BlockDustParticleMixin";
	static final String ENGINE = "net/minecraft/client/particle/ParticleEngine";
	static final String TERRAIN = "net/minecraft/client/particle/TerrainParticle";

	static final String ACCESSOR_ANNOTATION = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
	static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
	static final String SLICE = "Lorg/spongepowered/asm/mixin/injection/Slice;";
	static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";

	static final String DEAD_ACCESSOR = "getFactories";
	static final String DEAD_DESC = "()Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;";
	static final String FACTORIES = "factories";
	static final String PROVIDERS = "Ljava/util/Map;";
	static final String INT2OBJECT_MAP = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;";

	static final String STATE = "Lnet/minecraft/world/level/block/state/BlockState;";
	static final String YARN_IS = "Lnet/minecraft/block/BlockState;isOf(Lnet/minecraft/block/Block;)Z";
	static final String MOJ_IS = "Lnet/minecraft/world/level/block/state/BlockState;is(Lnet/minecraft/world/level/block/Block;)Z";
	static final String YARN_BLUE = "Lnet/minecraft/client/particle/BlockDustParticle;blue:F";
	static final String MOJ_BCOL = "Lnet/minecraft/client/particle/TerrainParticle;bCol:F";
	static final String EXTENSIONS = "net/neoforged/neoforge/client/extensions/common/IClientBlockExtensions";
	static final String EXT_DESC = "L" + EXTENSIONS + ";";
	static final String OF_DESC = "(" + STATE + ")" + EXT_DESC;
	static final String OF_TARGET = EXT_DESC + "of" + OF_DESC;
	static final String TINTED_DESC = "(" + STATE
			+ "Lnet/minecraft/client/multiplayer/ClientLevel;Lnet/minecraft/core/BlockPos;)Z";
	static final String TINTED_TARGET = EXT_DESC + "areBreakingParticlesTinted" + TINTED_DESC;

	static final String DUST_HANDLER = "removeUntintableParticles";
	static final String DUST_HANDLER_DESC = "(" + STATE + ")" + STATE;
	static final String CTOR_DESC = "(Lnet/minecraft/client/multiplayer/ClientLevel;DDDDDDL"
			+ "net/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)V";
	static final String CTOR_SELECTOR = "<init>" + CTOR_DESC;
	/** {@code BlockState} is the 9th argument (this=0, level=1, six doubles=2..13, state=14). */
	static final int STATE_SLOT = 14;

	private FabricParticlesMixinAdapter() {
	}

	/** @return the number of mixins adapted: 1 per mixin class, or 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		return switch (mixin.name) {
			case ACCESSOR_MIXIN -> adaptAccessor(mixin, targets);
			case DUST_MIXIN -> adaptDust(mixin, targets);
			default -> 0;
		};
	}

	private static int adaptAccessor(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode engine = targets.apply(ENGINE);
		if (engine == null || engine.fields == null || mixin.methods == null) return 0;
		if ((mixin.access & Opcodes.ACC_INTERFACE) == 0) return 0;
		// The proof: the merged engine stores providers in a Map keyed by Identifier and declares no Int2ObjectMap.
		boolean map = false;
		for (FieldNode field : engine.fields) {
			if (INT2OBJECT_MAP.equals(field.desc)) return 0;
			if ("providers".equals(field.name) && PROVIDERS.equals(field.desc)) map = true;
		}
		if (!map) return 0;

		MethodNode dead = null;
		for (MethodNode method : mixin.methods) {
			if (!DEAD_ACCESSOR.equals(method.name) || !DEAD_DESC.equals(method.desc)) continue;
			AnnotationNode accessor = annotation(method, ACCESSOR_ANNOTATION);
			if (accessor == null || !FACTORIES.equals(MixinFit.value(accessor, "value"))) return 0;
			dead = method;
			break;
		}
		if (dead == null) return 0;
		mixin.methods.remove(dead);
		ForbricLog.info("[Forbric/Particles] fabric-particles-v1's ParticleManagerAccessor dropped its getFactories "
				+ "accessor: the merged base keeps providers in a Map keyed by Identifier (no Int2ObjectMap field), and "
				+ "the factory registry already calls ParticleEngine.register(ParticleType, ParticleProvider)");
		return 1;
	}

	private static int adaptDust(ClassNode mixin, Function<String, ClassNode> targets) {
		ClassNode terrain = targets.apply(TERRAIN);
		if (terrain == null || terrain.methods == null || mixin.methods == null) return 0;
		MethodNode host = null;
		for (MethodNode method : terrain.methods) {
			if (CTOR_SELECTOR.equals(method.name + method.desc)) {
				host = method;
				break;
			}
		}
		if (host == null) return 0;
		int ofCalls = 0;
		int tintedCalls = 0;
		int isCalls = 0;
		for (AbstractInsnNode insn : host.instructions) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (EXTENSIONS.equals(call.owner) && "of".equals(call.name) && OF_DESC.equals(call.desc)) ofCalls++;
			else if (EXTENSIONS.equals(call.owner) && "areBreakingParticlesTinted".equals(call.name)
					&& TINTED_DESC.equals(call.desc)) tintedCalls++;
			else if (MOJ_IS.equals("L" + call.owner + ";" + call.name + call.desc)
					|| "net/minecraft/block/BlockState".equals(call.owner) && "isOf".equals(call.name)) isCalls++;
		}
		if (ofCalls != 1 || tintedCalls != 1 || isCalls != 0) return 0;
		if (!singleArgumentLoadBeforeExtension(host)) return 0;

		MethodNode handler = null;
		for (MethodNode method : mixin.methods) {
			if (DUST_HANDLER.equals(method.name) && DUST_HANDLER_DESC.equals(method.desc)) {
				handler = method;
				break;
			}
		}
		if (handler == null) return 0;
		AnnotationNode modify = annotation(handler, MODIFY_VARIABLE);
		if (modify == null) return 0;
		if (!Boolean.TRUE.equals(MixinFit.value(modify, "argsOnly"))
				|| !Integer.valueOf(1).equals(MixinFit.value(modify, "allow"))) {
			return 0;
		}
		List<AnnotationNode> modifyAt = MixinFit.atNodes(modify);
		if (modifyAt.size() != 1 || !"LOAD".equals(MixinFit.value(modifyAt.getFirst(), "value"))) return 0;
		if (!MixinFit.stringList(MixinFit.value(modify, "method")).equals(List.of(CTOR_SELECTOR))) return 0;
		Object sliceValue = MixinFit.value(modify, "slice");
		if (!(sliceValue instanceof AnnotationNode slice) || !SLICE.equals(slice.desc)) return 0;

		List<AnnotationNode> from = ats(MixinFit.value(slice, "from"));
		List<AnnotationNode> to = ats(MixinFit.value(slice, "to"));
		if (from.size() != 1 || to.size() != 1) return 0;
		AnnotationNode fromAt = from.getFirst();
		AnnotationNode toAt = to.getFirst();
		if (!"FIELD".equals(MixinFit.value(fromAt, "value")) || !Integer.valueOf(0).equals(MixinFit.value(fromAt, "ordinal"))) return 0;
		String fromTarget = String.valueOf(MixinFit.value(fromAt, "target"));
		if (!YARN_BLUE.equals(fromTarget) && !MOJ_BCOL.equals(fromTarget)) return 0;
		if (!"INVOKE".equals(MixinFit.value(toAt, "value"))) return 0;
		String toTarget = String.valueOf(MixinFit.value(toAt, "target"));
		if (!YARN_IS.equals(toTarget) && !MOJ_IS.equals(toTarget)) return 0;

		set(toAt, "target", OF_TARGET);
		ForbricLog.info("[Forbric/Particles] fabric-particles-v1's BlockDustParticleMixin slice now ends at "
				+ "IClientBlockExtensions.of(BlockState): the merged TerrainParticle constructor asks the client block "
				+ "extension whether to tint breaking particles instead of calling BlockState.is(Blocks.GRASS_BLOCK), "
				+ "and the one argument load in range is still the BlockState");
		return 1;
	}

	/**
	 * The slice {@code FIELD bCol ordinal 0 .. INVOKE IClientBlockExtensions.of} must hold exactly one load of the
	 * {@code BlockState} argument ({@code aload 14}) — what {@code @ModifyVariable(at = LOAD, argsOnly = true,
	 * allow = 1)} picks.
	 */
	private static boolean singleArgumentLoadBeforeExtension(MethodNode host) {
		boolean afterField = false;
		int stateLoads = 0;
		boolean foundOf = false;
		for (AbstractInsnNode insn : host.instructions) {
			if (insn instanceof FieldInsnNode field && TERRAIN.equals(field.owner) && "bCol".equals(field.name)
					&& "F".equals(field.desc) && field.getOpcode() == Opcodes.PUTFIELD) {
				if (afterField) return false;
				afterField = true;
				continue;
			}
			if (!afterField) continue;
			if (insn instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD) {
				if (load.var == STATE_SLOT) stateLoads++;
				continue;
			}
			if (insn instanceof MethodInsnNode call && EXTENSIONS.equals(call.owner) && "of".equals(call.name)
					&& OF_DESC.equals(call.desc)) {
				foundOf = true;
				break;
			}
		}
		return foundOf && stateLoads == 1;
	}

	private static AnnotationNode annotation(MethodNode method, String desc) {
		if (method.visibleAnnotations != null) {
			for (AnnotationNode a : method.visibleAnnotations) if (desc.equals(a.desc)) return a;
		}
		if (method.invisibleAnnotations != null) {
			for (AnnotationNode a : method.invisibleAnnotations) if (desc.equals(a.desc)) return a;
		}
		return null;
	}

	private static List<AnnotationNode> ats(Object value) {
		List<AnnotationNode> out = new ArrayList<>();
		if (value instanceof AnnotationNode a) {
			out.add(a);
		} else if (value instanceof List<?> list) {
			for (Object o : list) if (o instanceof AnnotationNode a && AT.equals(a.desc)) out.add(a);
		}
		return out;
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
