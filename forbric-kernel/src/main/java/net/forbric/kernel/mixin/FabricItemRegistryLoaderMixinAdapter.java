/* Copyright 2026 The Forbric Project. Licensed under the Apache License, Version 2.0. */
package net.forbric.kernel.mixin;

import java.util.List;
import java.util.function.Function;

import net.forbric.kernel.util.ForbricLog;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Drops fabric-item-api-v1's dead {@code RegistryLoaderMixin.enchantmentKey} on the merged base.
 *
 * <p>Measured on 1.21.1 (merged base, {@code javap -p -c}): fabric's handler is a {@code @WrapOperation} on
 * {@code MutableRegistry.add(RegistryKey, Object, RegistryEntryInfo)} inside
 * {@code RegistryDataLoader.loadElementFromResource}. NeoForge's merged body has no {@code add}/{@code register} call
 * there — it decodes into {@code Optional} and calls {@code Optional.ifPresentOrElse} with an invokedynamic consumer
 * capturing only {@code (WritableRegistry, ResourceKey, RegistrationInfo)} (offset 53); the registration sits in
 * {@code lambda$loadElementFromResource$13}. The capture omits the {@code Resource} slot 4 that
 * {@code EnchantmentUtil.determineSource(Resource)} needs, so:
 *
 * <ul>
 *   <li>Mixin reports {@code RegistryLoaderMixin enchantmentKey ... did not attach (final handler references=0);
 *       original minimum=1; required injection unavailable}.</li>
 *   <li>MixinExtras rejects the lambda hop measured in Round 212: {@code operation wrapper method ... has an
 *       invalid signature. Found unexpected argument type com.mojang.serialization.Decoder at index 6, expected
 *       net.minecraft.resources.Resource...}.</li>
 * </ul>
 *
 * <p>The replacement is not a handler move: {@code FabricEnchantmentRegistryTransformer} replaces that
 * {@code invokedynamic} with {@code KernelFabricEnchantments.lookupConsumer(registry, key, info, resource)}, whose
 * consumer mirrors the handler body (classify the pack source, run {@code EnchantmentUtil.modify} for
 * {@code Enchantment} values, then call the registry's {@code register}). The dead handler method is removed so
 * Mixin does not keep trying to resolve a {@code MutableRegistry.add} call that no longer exists.
 *
 * <p>{@code -Dforbric.fabricItemRegistryLoader=off} leaves the mixin as fabric-api wrote it.
 */
public final class FabricItemRegistryLoaderMixinAdapter {
	/** {@code off} leaves the handler in place. */
	public static final String PROPERTY = "forbric.fabricItemRegistryLoader";

	private static final String MIXIN = "net/fabricmc/fabric/mixin/item/RegistryLoaderMixin";
	private static final String TARGET = "net/minecraft/resources/RegistryDataLoader";
	private static final String HANDLER = "enchantmentKey";
	private static final String HANDLER_DESC = "(Lnet/minecraft/core/WritableRegistry;"
			+ "Lnet/minecraft/resources/ResourceKey;"
			+ "Ljava/lang/Object;"
			+ "Lnet/minecraft/core/RegistrationInfo;"
			+ "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;"
			+ "Lnet/minecraft/core/WritableRegistry;"
			+ "Lcom/mojang/serialization/Decoder;"
			+ "Lnet/minecraft/resources/RegistryOps;"
			+ "Lnet/minecraft/resources/ResourceKey;"
			+ "Lnet/minecraft/server/packs/resources/Resource;"
			+ "Lnet/minecraft/core/RegistrationInfo;)"
			+ "Lnet/minecraft/core/Holder$Reference;";
	private static final String WRAP_OPERATION =
			"Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
	private static final String LOAD_DESC = "(Lnet/minecraft/core/WritableRegistry;"
			+ "Lcom/mojang/serialization/Decoder;"
			+ "Lnet/minecraft/resources/RegistryOps;"
			+ "Lnet/minecraft/resources/ResourceKey;"
			+ "Lnet/minecraft/server/packs/resources/Resource;"
			+ "Lnet/minecraft/core/RegistrationInfo;)V";
	private static final String LOAD_SEL = "loadElementFromResource" + LOAD_DESC;
	private static final String YARN_SEL = "parseAndAdd";
	private static final String YARN_ADD = "Lnet/minecraft/registry/MutableRegistry;add("
			+ "Lnet/minecraft/registry/RegistryKey;Ljava/lang/Object;"
			+ "Lnet/minecraft/registry/entry/RegistryEntryInfo;)Lnet/minecraft/registry/entry/RegistryEntry$Reference;";
	private static final String MOJ_ADD = "Lnet/minecraft/core/WritableRegistry;register("
			+ "Lnet/minecraft/resources/ResourceKey;Ljava/lang/Object;"
			+ "Lnet/minecraft/core/RegistrationInfo;)Lnet/minecraft/core/Holder$Reference;";
	private static final String HELPER = "net/forbric/kernel/runtime/KernelFabricEnchantments";
	private static final String LOOKUP_DESC = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
			+ "Ljava/util/function/Consumer;";
	private static final String CONSUMER_CAPTURE = "(Lnet/minecraft/core/WritableRegistry;"
			+ "Lnet/minecraft/resources/ResourceKey;"
			+ "Lnet/minecraft/core/RegistrationInfo;)Ljava/util/function/Consumer;";

	private FabricItemRegistryLoaderMixinAdapter() {
	}

	/** @return 1 when the handler was dropped, 0 when the shape differs */
	public static int adapt(ClassNode mixin, Function<String, ClassNode> targets) {
		if ("off".equalsIgnoreCase(System.getProperty(PROPERTY, "on"))) return 0;
		if (!MIXIN.equals(mixin.name) || mixin.methods == null) return 0;
		ClassNode host = targets.apply(TARGET);
		if (host == null || host.methods == null) return 0;

		MethodNode load = null;
		for (MethodNode m : host.methods) {
			if ("loadElementFromResource".equals(m.name) && LOAD_DESC.equals(m.desc)) {
				load = m;
				break;
			}
		}
		if (load == null) return 0;

		// Proof on the host: the register call is not in this method, the old invokedynamic consumer is gone and
		// the kernel's lookupConsumer call is there exactly once.
		int adds = 0;
		int indys = 0;
		int helpers = 0;
		for (AbstractInsnNode insn : load.instructions) {
			if (insn instanceof MethodInsnNode call) {
				String spelled = "L" + call.owner + ";" + call.name + call.desc;
				if (YARN_ADD.equals(spelled) || MOJ_ADD.equals(spelled)) adds++;
				if (call.getOpcode() == Opcodes.INVOKESTATIC && HELPER.equals(call.owner)
						&& "lookupConsumer".equals(call.name) && LOOKUP_DESC.equals(call.desc)) helpers++;
			}
			if (insn instanceof InvokeDynamicInsnNode indy && "accept".equals(indy.name)
					&& CONSUMER_CAPTURE.equals(indy.desc)) indys++;
		}
		if (adds != 0 || indys != 0 || helpers != 1) return 0;

		// Proof on the mixin: one @WrapOperation handler on loadElementFromResource wrapping MutableRegistry.add.
		MethodNode handler = null;
		for (MethodNode m : mixin.methods) {
			if (HANDLER.equals(m.name) && HANDLER_DESC.equals(m.desc)) {
				handler = m;
				break;
			}
		}
		if (handler == null) return 0;
		AnnotationNode wrap = null;
		int wraps = 0;
		if (handler.visibleAnnotations != null) {
			for (AnnotationNode a : handler.visibleAnnotations) {
				if (WRAP_OPERATION.equals(a.desc)) {
					wrap = a;
					wraps++;
				}
			}
		}
		if (handler.invisibleAnnotations != null) {
			for (AnnotationNode a : handler.invisibleAnnotations) if (WRAP_OPERATION.equals(a.desc)) wraps++;
		}
		if (wraps != 1 || wrap == null) return 0;
		List<String> methods = MixinFit.stringList(MixinFit.value(wrap, "method"));
		if (methods.size() != 1) return 0;
		String selector = methods.getFirst();
		String answeredSelector = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_SEL);
		boolean selectorOk = LOAD_SEL.equals(selector) || YARN_SEL.equals(selector)
				|| (answeredSelector != null && (selector.equals(answeredSelector)
						|| answeredSelector.endsWith(";" + selector)));
		if (!selectorOk) return 0;
		List<AnnotationNode> ats = MixinFit.atNodes(wrap);
		if (ats.size() != 1) return 0;
		AnnotationNode at = ats.getFirst();
		if (!"INVOKE".equals(String.valueOf(MixinFit.value(at, "value")))) return 0;
		if (MixinFit.value(at, "ordinal") != null) return 0;
		Object target = MixinFit.value(at, "target");
		String spelledTarget = target instanceof String s ? s : null;
		String answeredTarget = MixinCapturedLocalsShim.refmapAnswer(mixin.name, YARN_ADD);
		boolean targetOk = YARN_ADD.equals(spelledTarget) || MOJ_ADD.equals(spelledTarget)
				|| (spelledTarget != null && spelledTarget.equals(answeredTarget));
		if (!targetOk) return 0;

		for (MethodNode m : mixin.methods) {
			if (m == handler || m.instructions == null) continue;
			for (AbstractInsnNode insn : m.instructions) {
				if (insn instanceof MethodInsnNode call && HANDLER.equals(call.name)
						&& HANDLER_DESC.equals(call.desc)) {
					return 0;
				}
			}
		}

		mixin.methods.remove(handler);
		ForbricLog.info("[Forbric/Mixin] " + mixin.name.replace('/', '.')
				+ ": enchantmentKey dropped - NeoForge replaced the MutableRegistry.add call in "
				+ "RegistryDataLoader.loadElementFromResource with Optional.ifPresentOrElse over a lambda whose "
				+ "capture has no Resource, so the @WrapOperation anchor resolves nowhere; "
				+ "FabricEnchantmentRegistryTransformer wires KernelFabricEnchantments.lookupConsumer(registry, "
				+ "key, info, resource) in its place so EnchantmentEvents.MODIFY still runs");
		return 1;
	}
}
