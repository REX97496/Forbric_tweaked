/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import net.forbric.kernel.util.ForbricLog;

/**
 * Pins a bare {@code method = "<init>"} selector on a field-wrapping {@code @WrapOperation} to the constructor
 * that actually writes the field, when the constructor Mixin binds by default does not.
 *
 * <p>A carrier routinely adds an overloaded constructor in front of vanilla's and turns vanilla's into a
 * delegating call. NeoForge and MinecraftForge both did this to {@code SpriteContents}: the four-argument
 * constructor now forwards to a five-argument one that takes a {@code ForgeTextureMetadata}, and only the
 * five-argument constructor writes {@code originalImage}. Mixin binds the bare constructor selector to the FIRST
 * declared constructor — the four-argument one — where the {@code @At(value = "FIELD", opcode = PUTFIELD)} point
 * has nothing to match, so Sodium's transparency scan and mipmap fill were skipped on the whole merged base.
 *
 * <p>The pin only fires when the default constructor has no point match and exactly ONE other declared constructor
 * has every point match exactly, the injector is a MixinExtras {@code @WrapOperation} on a single {@code FIELD}
 * point with no slice or ordinal, and the handler's leading parameters are that field's owner and type followed by
 * {@code Operation} (its return type void for a PUTFIELD). The replacement descriptor is one the target class
 * already declares, written as {@code <init>(…)V} in the selector Mixin will read.
 *
 * <p>{@code -Dforbric.mixinConstructorPin=off} leaves every selector alone.
 */
public final class MixinConstructorAnchorPin {
	static final String PROPERTY = "forbric.mixinConstructorPin";
	private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
	private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";

	private MixinConstructorAnchorPin() {
	}

	public static int pin(ClassNode mixin, Function<String, ClassNode> targets) {
		if (mixin == null || mixin.methods == null || targets == null) return 0;
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		List<String> targetNames = MixinOverloadPin.targetsOf(mixin);
		if (targetNames.isEmpty()) return 0;

		int pinned = 0;
		for (MethodNode handler : mixin.methods) {
			AnnotationNode injector = wrapOperation(handler);
			if (injector == null) continue;
			List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
			if (selectors.size() != 1 || !"<init>".equals(selectors.getFirst().trim())) continue;
			List<AnnotationNode> points = new ArrayList<>();
			if (!singleFieldPoints(injector, points)) continue;
			String desc = sharedDescriptor(handler, points, targetNames, targets);
			if (desc == null) continue;
			List<String> rewritten = new ArrayList<>(selectors);
			rewritten.set(0, "<init>" + desc);
			set(injector, "method", rewritten);
			ForbricLog.info("[Forbric/Mixin] %s#%s: method selector \"<init>\" binds the constructor declared first, "
					+ "which does not touch %s — pinned to <init>%s, the one constructor that does",
					mixin.name.replace('/', '.'), handler.name, member(points), desc);
			pinned++;
		}
		return pinned;
	}

	/** The {@code @WrapOperation} annotation on {@code method}, or null. */
	private static AnnotationNode wrapOperation(MethodNode method) {
		for (List<AnnotationNode> annotations : List.of(nullSafe(method.visibleAnnotations), nullSafe(method.invisibleAnnotations))) {
			for (AnnotationNode annotation : annotations) {
				if (WRAP_OPERATION.equals(annotation.desc)) return annotation;
			}
		}
		return null;
	}

	private static List<AnnotationNode> nullSafe(List<AnnotationNode> annotations) {
		return annotations == null ? List.of() : annotations;
	}

	/**
	 * Collects the injector's {@code @At} points when there is exactly one, it is a FIELD point naming one target
	 * with no slice, no ordinal and no shift — the shape whose match is decided purely by the member occurrence.
	 */
	private static boolean singleFieldPoints(AnnotationNode injector, List<AnnotationNode> out) {
		if (MixinFit.value(injector, "slice") != null) return false;
		List<AnnotationNode> all = MixinFit.atNodes(injector);
		if (all.size() != 1) return false;
		AnnotationNode at = all.getFirst();
		if (!AT.equals(at.desc)) return false;
		if (!"FIELD".equals(MixinFit.asString(MixinFit.value(at, "value")))) return false;
		if (!(MixinFit.value(at, "target") instanceof String)) return false;
		if (MixinFit.value(at, "ordinal") != null || MixinFit.value(at, "shift") != null) return false;
		out.add(at);
		return true;
	}

	/** The field write the single point names, when the handler is exactly its owner, its value and one Operation. */
	private static MixinFit.Member field(AnnotationNode at) {
		if (!(MixinFit.value(at, "target") instanceof String target)) return null;
		MixinFit.Member member = MixinFit.parseMember(target);
		if (member == null || member.owner() == null || member.desc() == null) return null;
		return member;
	}

	private static String member(List<AnnotationNode> points) {
		Object target = MixinFit.value(points.getFirst(), "target");
		return String.valueOf(target);
	}

	private static boolean handlerFits(MethodNode handler, MixinFit.Member field, int opcode) {
		if (opcode != Opcodes.PUTFIELD || field.desc().startsWith("(")) return false;
		Type[] args = Type.getArgumentTypes(handler.desc);
		if (args.length != 3) return false;
		if (!args[0].equals(Type.getObjectType(field.owner()))) return false;
		if (!args[1].equals(Type.getType(field.desc()))) return false;
		if (!args[2].equals(Type.getObjectType(OPERATION.substring(1, OPERATION.length() - 1)))) return false;
		return Type.getReturnType(handler.desc).equals(Type.VOID_TYPE);
	}

	private static String sharedDescriptor(MethodNode handler, List<AnnotationNode> points, List<String> targetNames,
			Function<String, ClassNode> targets) {
		AnnotationNode at = points.getFirst();
		MixinFit.Member field = field(at);
		if (field == null) return null;
		Object opcode = MixinFit.value(at, "opcode");
		int write = opcode instanceof Number n ? n.intValue() : Opcodes.PUTFIELD;
		if (!handlerFits(handler, field, write)) return null;

		String agreed = null;
		for (String targetName : targetNames) {
			ClassNode target = targets.apply(targetName);
			if (target == null) return null;
			String desc = pinForTarget(target, at, write);
			if (desc == null) return null;
			if (agreed != null && !agreed.equals(desc)) return null;
			agreed = desc;
		}
		return agreed;
	}

	/** The descriptor of the one constructor a bare {@code <init>} should bind instead, or null. */
	static String pinForTarget(ClassNode target, AnnotationNode at, int opcode) {
		MethodNode first = null;
		List<MethodNode> candidates = new ArrayList<>();
		for (MethodNode method : target.methods) {
			if (!"<init>".equals(method.name) || method.instructions == null) continue;
			boolean fits = touches(method, at, opcode);
			if (first == null) {
				first = method;
				if (fits) return null; // Mixin already binds the constructor that has this point
			} else if (fits) {
				candidates.add(method);
			}
		}
		return candidates.size() == 1 ? candidates.getFirst().desc : null;
	}

	/** Whether {@code constructor} contains exactly one instruction matching the point (and its opcode when given). */
	private static boolean touches(MethodNode constructor, AnnotationNode at, int opcode) {
		if (!(MixinFit.value(at, "target") instanceof String text)) return false;
		MixinFit.Member want = MixinFit.parseMember(text);
		if (want == null) return false;
		Object declaredOpcode = MixinFit.value(at, "opcode");
		boolean opcodeGiven = declaredOpcode instanceof Number;
		int matches = 0;
		for (AbstractInsnNode insn : constructor.instructions) {
			boolean hit = insn instanceof FieldInsnNode field && field.name.equals(want.name())
					&& (want.owner() == null || field.owner.equals(want.owner()))
					&& (want.desc() == null || field.desc.equals(want.desc()));
			if (!hit && insn instanceof MethodInsnNode call && call.name.equals(want.name())
					&& (want.owner() == null || call.owner.equals(want.owner()))
					&& (want.desc() == null || call.desc.equals(want.desc()))) hit = true;
			if (!hit) continue;
			if (opcodeGiven && insn.getOpcode() != opcode) continue;
			matches++;
		}
		return matches == 1;
	}

	private static void set(AnnotationNode annotation, String key, Object value) {
		for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
			if (key.equals(annotation.values.get(i))) {
				annotation.values.set(i + 1, value);
				return;
			}
		}
		annotation.values.add(key);
		annotation.values.add(value);
	}
}
