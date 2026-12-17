/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * An {@code @At(INVOKE)} point on a call the surviving carrier replaced with a call of the same shape under another
 * name.
 *
 * <p>Measured on 1.21.1: NeoForge's and Forge's patches to {@code ShaderInstance} read the shader id with
 * {@code ResourceLocation.parse(String)} at the two places vanilla called
 * {@code ResourceLocation.withDefaultNamespace(String)} (the native-reference classes: FABRIC calls
 * {@code withDefaultNamespace} twice, NEOFORGE and FORGE call {@code parse} at the same two sites). The descriptor is
 * identical — {@code (Ljava/lang/String;)Lnet/minecraft/resources/ResourceLocation;} — only the name differs, so the
 * anchor still means the same call and just has to name it. {@code fabric-rendering-v1}'s
 * {@code shader.ShaderProgramMixin} is written against the vanilla call:
 * {@code modifyId} and {@code allowNoneMinecraftId} are two {@code @WrapOperation} wrappers of
 * {@code Identifier.ofVanilla(String)} (Yarn for {@code withDefaultNamespace}) in {@code ShaderInstance.<init>} and
 * {@code ShaderInstance.getOrCreate}; the mixin applies only partially (4/6 anchors) and both handlers are skipped as
 * "did not attach", which is why every shader the register events hand to the game is an invalid id.
 *
 * <p>The move is only made when it is proved in the carrier's own code: the written target (raw or through the guest
 * jar's refmap) is a call of a concrete owner and descriptor, no selected host makes that call, and every selected host
 * makes exactly one call of the same owner and descriptor under another name, the same one in all hosts. The handler
 * is not touched — same owner, same descriptor, same return type, so a {@code @WrapOperation} handler still receives
 * the one argument it was written for.
 *
 * <p>An anchor in a constructor is left as written. A {@code @WrapOperation} there is not verifiable: the wrapper
 * hands {@code this} to MixinExtras' call site before the constructor has run its super call. Measured on 1.21.1 with
 * {@code modifyId} moved onto {@code ResourceLocation.parse} in {@code ShaderInstance.<init>(ResourceProvider, String,
 * VertexFormat)}: {@code java.lang.VerifyError: Bad type on operand stack … @13: invokespecial … Type uninitializedThis
 * (current frame, stack[2]) is not assignable to 'net/minecraft/client/renderer/ShaderInstance'} and the game crashed
 * while initialising (crash-2026-12-18_06.38.59-client.txt). {@code allowNoneMinecraftId}, anchored in the static
 * {@code ShaderInstance.getOrCreate}, is the one that moves.
 */
public final class MixinRenamedCall {
	/** {@code off} leaves every anchor as written. */
	public static final String PROPERTY = "forbric.mixinRenamedCall";

	private MixinRenamedCall() {
	}

	public static int adapt(ClassNode mixin, Function<String, ClassNode> targetsWithCode) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		int moved = 0;
		for (MethodNode handler : new ArrayList<>(mixin.methods)) {
			AnnotationNode injector = MixinFit.injectorOf(handler);
			if (injector == null) continue;
			List<AnnotationNode> ats = MixinFit.atNodes(injector);
			if (ats == null || ats.isEmpty()) continue;
			for (AnnotationNode at : ats) {
				String replacement = replacementFor(mixin, handler, injector, at, targetsWithCode);
				if (replacement == null) continue;
				set(at, "target", replacement);
				moved++;
			}
		}
		return moved;
	}

	/** The selector the carrier's call goes by, or null when this anchor is none of this pass's business. */
	private static String replacementFor(ClassNode mixin, MethodNode handler, AnnotationNode injector, AnnotationNode at,
			Function<String, ClassNode> targetsWithCode) {
		if (!"INVOKE".equals(MixinFit.value(at, "value"))) return null;
		if (!(MixinFit.value(at, "target") instanceof String spelled) || spelled.isEmpty()) return null;
		Object ordinal = MixinFit.value(at, "ordinal");
		if (ordinal != null && !Integer.valueOf(0).equals(ordinal)) return null;
		List<String> selectors = MixinFit.stringList(MixinFit.value(injector, "method"));
		if (selectors == null || selectors.isEmpty()) return null;

		List<MethodNode> hosts = new ArrayList<>();
		for (String targetName : MixinFit.mixinTargets(mixin)) {
			ClassNode target = targetsWithCode.apply(targetName);
			if (target == null || target.methods == null) continue;
			for (MethodNode method : target.methods) {
				if (!selected(method, selectors) || hosts.contains(method)) continue;
				// A constructor call site cannot carry a wrapper: `this` is uninitializedThis until the super call
				// returns, and the JVM refuses to pass it to the wrapper (VerifyError, measured; see class javadoc).
				if ("<init>".equals(method.name) || "<clinit>".equals(method.name)) return null;
				hosts.add(method);
			}
		}
		if (hosts.isEmpty()) return null;

		Member member = Member.parse(spelled);
		if (member == null || present(hosts, member)) return null;
		// A Yarn-spelled target names no call in the merged body; the guest jar's own refmap holds the selector the
		// mixin's spelling means.
		String answered = MixinCapturedLocalsShim.refmapAnswer(mixin.name, spelled);
		if (answered != null && !answered.equals(spelled)) {
			Member mapped = Member.parse(answered);
			if (mapped != null) {
				if (present(hosts, mapped)) return null;
				member = mapped;
			}
		}

		String replacement = null;
		for (MethodNode host : hosts) {
			Set<String> same = new LinkedHashSet<>();
			for (AbstractInsnNode insn : host.instructions.toArray()) {
				if (!(insn instanceof MethodInsnNode call)) continue;
				if (!call.owner.equals(member.owner()) || !call.desc.equals(member.desc())) continue;
				if (call.name.equals(member.name())) return null;
				same.add("L" + call.owner + ";" + call.name + call.desc);
			}
			if (same.size() != 1) return null;
			String only = same.iterator().next();
			if (replacement != null && !replacement.equals(only)) return null;
			replacement = only;
		}
		if (replacement == null) return null;
		ForbricLog.info("[Forbric/Mixin] %s.%s: @At(INVOKE) %s now names %s, the carrier's call of the same shape that"
				+ " took its place in %s", mixin.name.replace('/', '.'), handler.name, spelled, replacement,
				hosts.stream().map(h -> h.name + h.desc).distinct().toList());
		return replacement;
	}

	/** Whether any selected host makes the call {@code member} names. */
	private static boolean present(List<MethodNode> hosts, Member member) {
		for (MethodNode host : hosts) {
			for (AbstractInsnNode insn : host.instructions.toArray()) {
				if (!(insn instanceof MethodInsnNode call)) continue;
				if (call.owner.equals(member.owner()) && call.name.equals(member.name()) && call.desc.equals(member.desc())) return true;
			}
		}
		return false;
	}

	private static boolean selected(MethodNode method, List<String> selectors) {
		for (String selector : selectors) {
			int paren = selector.indexOf('(');
			String name = paren >= 0 ? selector.substring(0, paren) : selector;
			int semi = name.lastIndexOf(';');
			if (semi >= 0) name = name.substring(semi + 1);
			if (!method.name.equals(name)) continue;
			if (paren >= 0 && !method.desc.equals(selector.substring(paren))) continue;
			return true;
		}
		return false;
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

	/** An {@code @At} member selector: {@code Lowner;name(desc)ret} or {@code owner.name(desc)ret}. */
	private record Member(String owner, String name, String desc) {
		static Member parse(String text) {
			String s = text.trim();
			int paren = s.indexOf('(');
			if (paren <= 0) return null;
			String head = s.substring(0, paren);
			String tail = s.substring(paren);
			String owner;
			String name;
			int semi = head.lastIndexOf(';');
			if (semi > 0 && head.startsWith("L")) {
				owner = head.substring(1, semi);
				name = head.substring(semi + 1);
			} else {
				int dot = head.lastIndexOf('.');
				if (dot <= 0) return null;
				owner = head.substring(0, dot).replace('.', '/');
				name = head.substring(dot + 1);
			}
			if (owner.isEmpty() || name.isEmpty()) return null;
			return new Member(owner, name, tail);
		}
	}
}
