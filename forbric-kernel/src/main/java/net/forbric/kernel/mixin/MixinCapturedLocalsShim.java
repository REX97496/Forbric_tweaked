/*
 * Copyright 2026 The Forbric Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.forbric.kernel.mixin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import net.forbric.kernel.remap.GuestJarRemap;
import net.forbric.kernel.util.ForbricLog;

/**
 * Rewrites an {@code @Inject(locals = CAPTURE_...)} handler whose captured local list is not the prefix of what the
 * merged method actually has in scope at the injection point, because a carrier patch put its own local in between
 * (or the method has one the mixin was not written against).
 *
 * <p>Mixin compares the handler's captured locals with the first N locals in scope at the target instruction and,
 * when they differ, skips the injection (FAIL_SOFT after {@link MixinLocalsCapture}) or throws (FAIL_HARD before
 * it). The values the mixin asked for are still in scope — only their positions moved or a foreign local sits in the
 * way. This pass wraps the handler in an outer {@code @Inject} whose captured list is the real in-scope prefix, and
 * whose body hands the inner handler exactly the values it named, in the order it named them.
 *
 * <p>All-or-nothing: a handler is only wrapped when every value it captures is found in the in-scope list, the
 * target method and injection point resolve uniquely, and the leading "call site" parameters are either none or
 * all of the target method's arguments (Mixin's own rule for handler parameters).
 */
public final class MixinCapturedLocalsShim {
	static final String PROPERTY = "forbric.capturedLocalsShim";

	private static final String INJECT_DESC = "Lorg/spongepowered/asm/mixin/injection/Inject;";
	private static final String LOCAL_CAPTURE_DESC = "Lorg/spongepowered/asm/mixin/injection/callback/LocalCapture;";
	private static final String CALLBACK_INFO = "org/spongepowered/asm/mixin/injection/callback/CallbackInfo";
	private static final String CALLBACK_INFO_RETURNABLE =
			"org/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable";

	/** Distinctive suffix so a second pass over the same class recognises its own work. */
	static final String INNER_SUFFIX = "$forbriclocals";

	private MixinCapturedLocalsShim() {
	}

	public static boolean enabled() {
		return !"off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"));
	}

	/**
	 * Wraps every locals-capturing {@code @Inject} handler in {@code mixin} whose captured list does not match the
	 * merged method's in-scope locals at the injection point but whose values are all there.
	 *
	 * @return how many handlers were wrapped
	 */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if (!enabled() || mixin == null || mixin.methods == null || targets == null) return 0;
		List<String> targetNames = MixinOverloadPin.targetsOf(mixin);
		if (targetNames.isEmpty()) return 0;

		List<MethodNode> added = new ArrayList<>();
		int wrapped = 0;
		for (MethodNode handler : new ArrayList<>(mixin.methods)) {
			if (handler.name.contains(INNER_SUFFIX)) continue;
			AnnotationNode inject = injectOf(handler);
			if (inject == null || !capturesLocals(inject)) continue;
			String selector = onlySelector(inject);
			if (selector == null) continue;

			ClassNode[] ownerOut = new ClassNode[1];
			MethodNode target = targetOf(selector, targetNames, targets, ownerOut);
			if (target == null) continue;
			ClassNode owner = ownerOut[0];

			AbstractInsnNode point = atPointOf(mixin, inject, target);
			if (point == null) continue;

			Type[] params = Type.getArgumentTypes(handler.desc);
			int callback = callbackIndex(params);
			if (callback < 0) continue;
			Type[] hostArgs = Arrays.copyOf(params, callback);
			Type[] captured = Arrays.copyOfRange(params, callback + 1, params.length);
			if (captured.length == 0) continue;
			Type[] targetArgs = Type.getArgumentTypes(target.desc);
			if (hostArgs.length != 0 && !Arrays.equals(hostArgs, targetArgs)) continue;

			List<Type> available = availableLocals(owner, target, point);
			if (alreadyFits(captured, available)) continue;
			int[] mapping = mapCaptured(captured, available);
			if (mapping == null) continue;
			int needed = 0;
			for (int index : mapping) needed = Math.max(needed, index + 1);
			Type[] prefix = available.subList(0, needed).toArray(new Type[0]);

			MethodNode outer = wrap(mixin, handler, inject, hostArgs, params[callback], captured, prefix, mapping);
			added.add(outer);
			wrapped++;
			ForbricLog.info("[Forbric/Mixin] %s.%s captures %d local(s) that sit elsewhere in the merged %s.%s — "
					+ "in scope there: %s; wrapped so it is handed %s in the order it asked for", mixin.name, outer.name,
					captured.length, owner.name, target.name, available, Arrays.toString(captured));
		}
		mixin.methods.addAll(added);
		return wrapped;
	}

	private static AnnotationNode injectOf(MethodNode method) {
		AnnotationNode found = find(method.visibleAnnotations);
		return found != null ? found : find(method.invisibleAnnotations);
	}

	private static AnnotationNode find(List<AnnotationNode> annotations) {
		if (annotations == null) return null;
		for (AnnotationNode annotation : annotations) {
			if (INJECT_DESC.equals(annotation.desc)) return annotation;
		}
		return null;
	}

	private static List<AnnotationNode> withoutInject(List<AnnotationNode> annotations) {
		if (annotations == null) return null;
		List<AnnotationNode> kept = new ArrayList<>();
		for (AnnotationNode annotation : annotations) {
			if (!INJECT_DESC.equals(annotation.desc)) kept.add(annotation);
		}
		return kept;
	}

	private static boolean capturesLocals(AnnotationNode inject) {
		if (inject.values == null) return false;
		for (int i = 0; i + 1 < inject.values.size(); i += 2) {
			if (!"locals".equals(inject.values.get(i))) continue;
			if (inject.values.get(i + 1) instanceof String[] enumValue && enumValue.length == 2
					&& LOCAL_CAPTURE_DESC.equals(enumValue[0])
					&& ("CAPTURE_FAILHARD".equals(enumValue[1]) || "CAPTURE_FAILSOFT".equals(enumValue[1]))) {
				return true;
			}
		}
		return false;
	}

	private static String onlySelector(AnnotationNode inject) {
		if (inject.values == null) return null;
		for (int i = 0; i + 1 < inject.values.size(); i += 2) {
			if (!"method".equals(inject.values.get(i)) || !(inject.values.get(i + 1) instanceof List<?> raw)) continue;
			if (raw.size() != 1 || !(raw.get(0) instanceof String selector)) return null;
			String s = selector.trim();
			int paren = s.indexOf('('), semi = s.indexOf(';');
			if (s.isEmpty() || semi >= 0 && (paren < 0 || semi < paren)) return null;
			if (s.indexOf('*') >= 0 || s.startsWith("/") || s.indexOf(' ') >= 0 || s.indexOf('=') >= 0) return null;
			return s;
		}
		return null;
	}

	private static MethodNode targetOf(String selector, List<String> targetNames, Function<String, ClassNode> targets,
			ClassNode[] ownerOut) {
		String name = selector;
		String desc = null;
		int paren = selector.indexOf('(');
		if (paren >= 0) {
			name = selector.substring(0, paren);
			desc = selector.substring(paren);
		}
		MethodNode only = null;
		for (String targetName : targetNames) {
			ClassNode target = targets.apply(targetName);
			if (target == null || target.methods == null) continue;
			for (MethodNode method : target.methods) {
				if (!method.name.equals(name)) continue;
				if (desc != null && !method.desc.equals(desc)) continue;
				if (only != null) return null;
				only = method;
				ownerOut[0] = target;
			}
		}
		return only;
	}

	/** The call instruction an {@code @At(INVOKE)} annotation names in {@code target}, or null. */
	private static AbstractInsnNode atPointOf(ClassNode mixin, AnnotationNode inject, MethodNode target) {
		List<AnnotationNode> ats = MixinFit.atNodes(inject);
		if (ats == null || ats.size() != 1) return null;
		AnnotationNode at = ats.get(0);
		if (!"INVOKE".equals(MixinFit.value(at, "value"))) return null;
		Object spelled = MixinFit.value(at, "target");
		if (!(spelled instanceof String text) || text.isEmpty()) return null;
		Member member = Member.parse(text);
		int ordinal = 0;
		Object o = MixinFit.value(at, "ordinal");
		if (o instanceof Number n) ordinal = n.intValue();
		boolean after = "AFTER".equals(MixinFit.value(at, "shift"));

		AbstractInsnNode chosen = member == null ? null : select(member, target, ordinal);
		if (chosen == null) {
			// Mixin resolves a Yarn-spelled @At target through the guest jar's own refmap at apply time; the string
			// written in the class is still the authored one. Ask the same refmap rows the rewrite pass read.
			String resolved = refmapAnswer(mixin.name, text);
			if (resolved != null && !resolved.equals(text)) {
				Member mapped = Member.parse(resolved);
				if (mapped != null) chosen = select(mapped, target, ordinal);
			}
		}
		if (chosen == null) return null;
		if (!after) return chosen;
		for (AbstractInsnNode insn = chosen.getNext(); insn != null; insn = insn.getNext()) {
			if (insn instanceof LabelNode || insn instanceof FrameNode || insn instanceof LineNumberNode) continue;
			return insn;
		}
		return null;
	}

	private static AbstractInsnNode select(Member member, MethodNode target, int ordinal) {
		int seen = 0;
		for (AbstractInsnNode insn : target.instructions.toArray()) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (!member.matches(call)) continue;
			if (seen++ == ordinal) return insn;
		}
		return null;
	}

	/** Refmap answers per mixin class, read once from the guest jar that serves it. */
	private static final Map<String, Map<String, String>> REFMAP_ANSWERS = new java.util.concurrent.ConcurrentHashMap<>();

	static String refmapAnswer(String mixinName, String selector) {
		Map<String, String> answers = REFMAP_ANSWERS.computeIfAbsent(mixinName, MixinCapturedLocalsShim::readAnswers);
		return answers.get(selector);
	}

	/**
	 * Every refmap row for {@code mixinName}, from the jar that serves the mixin class (or, when the loader does
	 * not name one, from the rewritten guest jars). The values in a rewritten jar's refmap are the selectors the
	 * merged base declares; the keys are the selectors the mixin authored.
	 */
	private static Map<String, String> readAnswers(String mixinName) {
		Map<String, String> answers = new HashMap<>();
		Path jar = ForbricMixinService.jarOfMixinClass(mixinName);
		if (jar != null) readJarRefmaps(jar, mixinName, answers);
		if (answers.isEmpty()) {
			Path dir = GuestJarRemap.remappedCacheDir();
			if (dir != null && Files.isDirectory(dir)) {
				try (java.nio.file.DirectoryStream<Path> jars = Files.newDirectoryStream(dir, "*.jar")) {
					for (Path each : jars) {
						readJarRefmaps(each, mixinName, answers);
						if (!answers.isEmpty()) break;
					}
				} catch (IOException | RuntimeException unreadable) {
					ForbricLog.debug("[Forbric/Mixin] guest refmaps not readable from %s: %s", dir, unreadable.toString());
				}
			}
		}
		return answers;
	}

	private static void readJarRefmaps(Path jar, String mixinName, Map<String, String> into) {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			Enumeration<? extends ZipEntry> entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				if (entry.isDirectory() || !entry.getName().endsWith("-refmap.json")) continue;
				String text;
				try (InputStream in = zip.getInputStream(entry)) {
					text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
				}
				Map<String, String> block = GuestJarRemap.refmapSelectorsIncludingBareMembers(text).get(mixinName);
				if (block != null) into.putAll(block);
			}
		} catch (IOException | RuntimeException unreadable) {
			ForbricLog.debug("[Forbric/Mixin] refmap of %s not readable: %s", jar.getFileName(), unreadable.toString());
		}
	}

	private record Member(String owner, String name, String desc) {
		static Member parse(String text) {
			String rest = text.trim();
			int paren = rest.indexOf('(');
			String head = paren >= 0 ? rest.substring(0, paren) : rest;
			String desc = paren >= 0 ? rest.substring(paren) : null;
			String owner = null;
			String name = head;
			int dot = head.lastIndexOf('.');
			int slash = head.lastIndexOf('/');
			int semi = head.lastIndexOf(';');
			if (semi >= 0) {
				owner = head.substring(0, semi + 1);
				name = head.substring(semi + 1);
				if (owner.startsWith("L") && owner.endsWith(";")) owner = owner.substring(1, owner.length() - 1);
			} else if (dot > slash) {
				owner = head.substring(0, dot);
				name = head.substring(dot + 1);
			}
			owner = owner == null ? null : GuestNormalizer.className(owner);
			if (name.isEmpty()) return null;
			return new Member(owner, name, desc);
		}

		boolean matches(MethodInsnNode call) {
			if (!name.equals(call.name)) return false;
			if (desc != null && !desc.equals(call.desc)) return false;
			return owner == null || owner.equals(call.owner);
		}
	}

	/** Normalises an owner spelling (dotted, internal, or with an L…; wrapper) to an internal name. */
	private static final class GuestNormalizer {
		static String className(String raw) {
			String s = raw.trim();
			if (s.startsWith("L") && s.endsWith(";")) s = s.substring(1, s.length() - 1);
			return s.replace('.', '/');
		}
	}

	private static int callbackIndex(Type[] params) {
		for (int i = 0; i < params.length; i++) {
			String internal = params[i].getSort() == Type.OBJECT ? params[i].getInternalName() : "";
			if (CALLBACK_INFO.equals(internal) || CALLBACK_INFO_RETURNABLE.equals(internal)) return i;
		}
		return -1;
	}

	/** Whether Mixin itself will accept {@code captured} as the prefix of {@code available}. */
	private static boolean alreadyFits(Type[] captured, List<Type> available) {
		if (captured.length > available.size()) return false;
		for (int i = 0; i < captured.length; i++) {
			if (!captured[i].equals(available.get(i))) return false;
		}
		return true;
	}

	/** For each captured type, the index of an unused occurrence in {@code available}; null when one is missing. */
	private static int[] mapCaptured(Type[] captured, List<Type> available) {
		int[] mapping = new int[captured.length];
		boolean[] used = new boolean[available.size()];
		for (int i = 0; i < captured.length; i++) {
			int found = -1;
			for (int j = 0; j < available.size(); j++) {
				if (!used[j] && available.get(j).equals(captured[i])) {
					found = j;
					break;
				}
			}
			if (found < 0) return null;
			used[found] = true;
			mapping[i] = found;
		}
		return mapping;
	}

	/**
	 * The locals in scope at {@code point} in {@code method}, in slot order, excluding {@code this} and the declared
	 * parameters — the list Mixin compares a handler's captured locals against (reconstructed from the
	 * StackMapTable frames, because javac does not put every live slot in the LocalVariableTable).
	 */
	static List<Type> availableLocals(ClassNode owner, MethodNode method, AbstractInsnNode point) {
		boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
		List<Object> slots = new ArrayList<>();
		if (!isStatic) slots.add(owner.name);
		for (Type arg : Type.getArgumentTypes(method.desc)) {
			slots.add(tokenOf(arg));
			if (arg.getSize() == 2) slots.add(Opcodes.TOP);
		}
		int firstLocal = slots.size();

		for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null && insn != point;
				insn = insn.getNext()) {
			if (!(insn instanceof FrameNode frame)) continue;
			switch (frame.type) {
				case Opcodes.F_NEW, Opcodes.F_FULL -> {
					slots.clear();
					if (frame.local != null) slots.addAll(frame.local);
				}
				case Opcodes.F_APPEND -> {
					if (frame.local != null) slots.addAll(frame.local);
				}
				case Opcodes.F_CHOP -> {
					int count = frame.local == null ? 0 : frame.local.size();
					for (int i = 0; i < count && !slots.isEmpty(); i++) slots.remove(slots.size() - 1);
				}
				default -> {
				}
			}
		}

		List<Type> available = new ArrayList<>();
		for (int slot = firstLocal; slot < slots.size(); slot++) {
			Type type = typeOf(slots.get(slot));
			if (type != null) available.add(type);
		}
		return available;
	}

	private static Object tokenOf(Type arg) {
		return switch (arg.getSort()) {
			case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> Opcodes.INTEGER;
			case Type.FLOAT -> Opcodes.FLOAT;
			case Type.LONG -> Opcodes.LONG;
			case Type.DOUBLE -> Opcodes.DOUBLE;
			default -> arg.getDescriptor();
		};
	}

	private static Type typeOf(Object entry) {
		if (entry instanceof String s) {
			if (s.length() == 1) return Type.getType(s);
			return s.startsWith("[") ? Type.getType(s) : Type.getObjectType(s);
		}
		if (entry instanceof Integer code) {
			// ASM's frame opcodes are not compile-time constants in this asm version, so compare by value.
			if (code == Opcodes.INTEGER) return Type.INT_TYPE;
			if (code == Opcodes.FLOAT) return Type.FLOAT_TYPE;
			if (code == Opcodes.LONG) return Type.LONG_TYPE;
			if (code == Opcodes.DOUBLE) return Type.DOUBLE_TYPE;
			return null;
		}
		return null;
	}

	private static MethodNode wrap(ClassNode mixin, MethodNode handler, AnnotationNode inject, Type[] hostArgs,
			Type callback, Type[] captured, Type[] prefix, int[] mapping) {
		boolean isStatic = (handler.access & Opcodes.ACC_STATIC) != 0;
		Type[] innerParams = Type.getArgumentTypes(handler.desc);
		Type[] outerParams = new Type[hostArgs.length + 1 + prefix.length];
		System.arraycopy(hostArgs, 0, outerParams, 0, hostArgs.length);
		outerParams[hostArgs.length] = callback;
		System.arraycopy(prefix, 0, outerParams, hostArgs.length + 1, prefix.length);

		String outerName = handler.name;
		String innerName = MixinHandlerShim.asideName(mixin.name, outerName, INNER_SUFFIX);

		MethodNode outer = new MethodNode(Opcodes.ASM9, handler.access, outerName,
				Type.getMethodDescriptor(Type.VOID_TYPE, outerParams), null, null);
		outer.visibleAnnotations = new ArrayList<>();
		outer.visibleAnnotations.add(inject);

		int[] outerSlots = slotsOf(outerParams, isStatic);
		int stack = 0;
		if (!isStatic) {
			outer.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
			stack++;
		}
		for (int i = 0; i < hostArgs.length; i++) {
			outer.instructions.add(new VarInsnNode(hostArgs[i].getOpcode(Opcodes.ILOAD), outerSlots[i]));
			stack += hostArgs[i].getSize();
		}
		outer.instructions.add(new VarInsnNode(callback.getOpcode(Opcodes.ILOAD), outerSlots[hostArgs.length]));
		stack += callback.getSize();
		for (int i = 0; i < captured.length; i++) {
			int outerIndex = hostArgs.length + 1 + mapping[i];
			outer.instructions.add(new VarInsnNode(captured[i].getOpcode(Opcodes.ILOAD), outerSlots[outerIndex]));
			stack += captured[i].getSize();
		}
		outer.instructions.add(MixinHandlerShim.callOwn(mixin, isStatic, innerName, handler.desc));
		outer.instructions.add(new InsnNode(Opcodes.RETURN));
		outer.maxStack = stack;
		outer.maxLocals = outerSlots[outerParams.length];

		handler.name = innerName;
		handler.visibleAnnotations = withoutInject(handler.visibleAnnotations);
		handler.invisibleAnnotations = withoutInject(handler.invisibleAnnotations);
		return outer;
	}

	/** Local slot of each parameter, plus one past the end; longs and doubles take two. */
	private static int[] slotsOf(Type[] params, boolean isStatic) {
		int[] slots = new int[params.length + 1];
		int slot = isStatic ? 0 : 1;
		for (int i = 0; i < params.length; i++) {
			slots[i] = slot;
			slot += params[i].getSize();
		}
		slots[params.length] = slot;
		return slots;
	}
}
