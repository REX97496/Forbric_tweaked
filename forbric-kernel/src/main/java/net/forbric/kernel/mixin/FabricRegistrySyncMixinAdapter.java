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
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Drops the numeric-ID tracking hooks Fabric Registry Sync adds to the three client color/particle maps.
 *
 * <p>The remapped guest jar's {@code BlockColorsMixin}, {@code ItemColorsMixin} and
 * {@code ParticleManagerMixin} shadow {@code IdMapper} / {@code Int2ObjectMap} fields and register
 * them with {@code IdListTracker.register} / {@code Int2ObjectMapTracker.register} so that Fabric's
 * numeric raw-ID remap can re-index those lists. The merged 1.21.1 base stores the same maps keyed
 * by {@code Block}, {@code Item} and {@code ResourceLocation} ({@code BlockColors.blockColors},
 * {@code ItemColors.itemColors}, {@code ParticleEngine.providers}); the shadowed numeric-ID fields
 * do not exist there, so Mixin refuses each whole mixin and the load report lists
 * fabric-registry-sync-v0 as partially applied. Since there is no numeric ID to remap, the tracking
 * hooks are dead on this base: this adapter removes the one {@code @Shadow} field and its
 * {@code <init>} hook, leaving an empty mixin Mixin can apply harmlessly.
 *
 * <p>Every shape that does not match the measured 1.21.1 classes exactly, and
 * {@code -Dforbric.fabricRegistrySync=off}, leaves the mixin untouched.
 */
public final class FabricRegistrySyncMixinAdapter {
	/** {@code off} leaves the mixins in place. */
	public static final String PROPERTY = "forbric.fabricRegistrySync";

	static final String BLOCK_MIXIN = "net/fabricmc/fabric/mixin/registry/sync/client/BlockColorsMixin";
	static final String ITEM_MIXIN = "net/fabricmc/fabric/mixin/registry/sync/client/ItemColorsMixin";
	static final String PARTICLE_MIXIN = "net/fabricmc/fabric/mixin/registry/sync/client/ParticleManagerMixin";

	static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
	static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	static final String CALLBACK_INFO = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";

	private static final String MAP_DESC = "Ljava/util/Map;";
	private static final String ID_MAPPER = "Lnet/minecraft/core/IdMapper;";
	private static final String INT2OBJECT = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;";
	private static final String CARRIER_DESC = "(Lnet/minecraft/client/multiplayer/ClientLevel;"
			+ "Lnet/minecraft/client/renderer/texture/TextureManager;" + CALLBACK_INFO + ")V";

	private static final String ID_LIST_TRACKER = "net/fabricmc/fabric/impl/registry/sync/trackers/IdListTracker";
	private static final String ID_LIST_DESC = "(Lnet/minecraft/core/Registry;Ljava/lang/String;"
			+ "Lnet/minecraft/core/IdMapper;)V";
	private static final String INT2OBJECT_TRACKER =
			"net/fabricmc/fabric/impl/registry/sync/trackers/Int2ObjectMapTracker";
	private static final String INT2OBJECT_DESC = "(Lnet/minecraft/core/Registry;Ljava/lang/String;"
			+ "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;)V";

	private record Spec(String mixin, String host, String hostMapField, String shadowName, String shadowDesc,
			String handlerName, String handlerDesc, String trackerOwner, String trackerDesc) {
	}

	private static final Spec BLOCK = new Spec(BLOCK_MIXIN, "net/minecraft/client/color/block/BlockColors",
			"blockColors", "field_1995", ID_MAPPER, "create", "(" + CALLBACK_INFO + ")V",
			ID_LIST_TRACKER, ID_LIST_DESC);
	private static final Spec ITEM = new Spec(ITEM_MIXIN, "net/minecraft/client/color/item/ItemColors",
			"itemColors", "field_1996", ID_MAPPER, "create", "(" + CALLBACK_INFO + ")V",
			ID_LIST_TRACKER, ID_LIST_DESC);
	private static final Spec PARTICLE = new Spec(PARTICLE_MIXIN, "net/minecraft/client/particle/ParticleEngine",
			"providers", "field_3835", INT2OBJECT, "onInit", CARRIER_DESC,
			INT2OBJECT_TRACKER, INT2OBJECT_DESC);

	private FabricRegistrySyncMixinAdapter() {
	}

	/** Whether this is one of the three registry-sync client mixins this adapter knows. */
	static boolean matches(ClassNode mixin) {
		return mixin != null && (BLOCK_MIXIN.equals(mixin.name) || ITEM_MIXIN.equals(mixin.name)
				|| PARTICLE_MIXIN.equals(mixin.name));
	}

	private static Spec spec(String name) {
		if (BLOCK_MIXIN.equals(name)) return BLOCK;
		if (ITEM_MIXIN.equals(name)) return ITEM;
		if (PARTICLE_MIXIN.equals(name)) return PARTICLE;
		return null;
	}

	/** @return 1 when the shadow field and its hook were dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		return adapt(mixin, targets, true);
	}

	/** The discovery-time calls judge a copy and pass {@code announce=false} so one drop is logged once. */
	static int adapt(ClassNode mixin, Function<String, ClassNode> targets, boolean announce) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (mixin == null || mixin.name == null || mixin.fields == null || mixin.methods == null) return 0;
		Spec spec = spec(mixin.name);
		if (spec == null) return 0;

		ClassNode host = targets.apply(spec.host);
		if (host == null || host.fields == null || host.methods == null) return 0;
		// The merged host must really key the map by object/Identifier and must not declare the shadowed type.
		if (field(host, spec.hostMapField, MAP_DESC) == null) return 0;
		for (FieldNode f : host.fields) {
			if (spec.shadowDesc.equals(f.desc)) return 0;
		}

		// The guest mixin must have exactly the measured shadow field and no other members to leave unresolved.
		if (mixin.fields.size() != 1) return 0;
		FieldNode shadow = mixin.fields.getFirst();
		if (!spec.shadowName.equals(shadow.name) || !spec.shadowDesc.equals(shadow.desc)
				|| (shadow.access & Opcodes.ACC_STATIC) != 0) {
			return 0;
		}
		if (!hasAnnotation(shadow.visibleAnnotations, SHADOW)
				&& !hasAnnotation(shadow.invisibleAnnotations, SHADOW)) {
			return 0;
		}

		MethodNode handler = method(mixin, spec.handlerName, spec.handlerDesc);
		if (handler == null) return 0;
		int injectors = 0;
		for (MethodNode m : mixin.methods) {
			injectors += countInjectorAnnotations(m);
		}
		if (injectors != 1) return 0;

		AnnotationNode inject = uniqueAnnotation(handler, INJECT);
		if (inject == null) return 0;
		if (!hasInitSelector(MixinFit.stringList(MixinFit.value(inject, "method")))) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(inject);
		if (ats.size() != 1) return 0;
		if (!"RETURN".equals(MixinFit.asString(MixinFit.value(ats.getFirst(), "value")))) return 0;

		int trackerCalls = 0;
		int shadowRefs = 0;
		int shadowReads = 0;
		for (AbstractInsnNode insn : handler.instructions) {
			if (insn instanceof MethodInsnNode call && spec.trackerOwner.equals(call.owner)
					&& "register".equals(call.name) && spec.trackerDesc.equals(call.desc)) {
				trackerCalls++;
			}
			if (insn instanceof FieldInsnNode field && spec.shadowName.equals(field.name)
					&& spec.shadowDesc.equals(field.desc)) {
				shadowRefs++;
				if (field.getOpcode() == Opcodes.GETFIELD && spec.mixin.equals(field.owner)) shadowReads++;
			}
		}
		if (trackerCalls != 1 || shadowRefs != 1 || shadowReads != 1) return 0;
		if (calledElsewhere(mixin, handler)) return 0;
		if (fieldUsedElsewhere(mixin, handler, spec.shadowName, spec.shadowDesc)) return 0;

		mixin.methods.remove(handler);
		mixin.fields.remove(shadow);
		if (announce) {
			ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
					+ ": dropped " + spec.handlerName + " and @Shadow " + spec.shadowName
					+ " - merged " + spec.host.replace('/', '.') + " keys its map at " + spec.hostMapField
					+ " by object, not by a numeric registry ID, so the Fabric Registry Sync ID tracker has "
					+ "nothing to remap here");
		}
		return 1;
	}

	private static boolean hasAnnotation(List<AnnotationNode> annotations, String descriptor) {
		if (annotations == null) return false;
		for (AnnotationNode a : annotations) if (descriptor.equals(a.desc)) return true;
		return false;
	}

	private static int countInjectorAnnotations(MethodNode method) {
		int count = 0;
		if (method.visibleAnnotations != null) {
			for (AnnotationNode a : method.visibleAnnotations) {
				if (a.desc != null && a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")) count++;
			}
		}
		if (method.invisibleAnnotations != null) {
			for (AnnotationNode a : method.invisibleAnnotations) {
				if (a.desc != null && a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")) count++;
			}
		}
		return count;
	}

	private static boolean hasInitSelector(List<String> methods) {
		for (String method : methods) {
			if (method.equals("<init>") || method.startsWith("<init>(")) return true;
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

	private static boolean fieldUsedElsewhere(ClassNode mixin, MethodNode handler, String name, String desc) {
		for (MethodNode m : mixin.methods) {
			if (m == handler || m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof FieldInsnNode field && name.equals(field.name) && desc.equals(field.desc)) {
					return true;
				}
			}
		}
		return false;
	}
}
